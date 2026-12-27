/*
 * Three fingers on a touchpad as on a MacBook. GNOME puts the picture exactly where the fingers are, with every tremble of
 * theirs, and lets go of it with a short animation. Here the picture hangs on a spring: a tight one between it and the
 * fingers (what SwiftUI calls interactiveSpring), and a softer one, with the speed it has then, to where it comes to rest.
 *
 * What is chosen when the fingers are lifted, and all else, stays with GNOME. On the screen itself the picture stays under the fingers;
 * there only the way after them is softer.
 */
import Clutter from 'gi://Clutter';
import Graphene from 'gi://Graphene';

import {InjectionManager} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import {SwipeTracker} from 'resource:///org/gnome/shell/ui/swipeTracker.js';

const SCROLLING = 1;                // State in swipeTracker.js
const FOLLOW = 2 * Math.PI / 0.15;  // a spring's response is the time of one swing, in seconds
const DAMPING = 0.86;
const REST = 2 * Math.PI / 0.45;    // this one does not swing
const SWINGS = 7;                   // REST times the seconds until it has arrived, but for less than a hundredth of the way
// The way of that spring as a curve that Clutter draws by itself (it calls no functions of ours for this): by the speed at the start,
// in REST ways a second, where its two handles are. They fit within 0.02 of the way for all but a picture that still goes back.
const HANDLES = [[-1, 0.12, 0.15], [-0.5, 0.14, 0.12], [0, 0.16, 0.12], [0.25, 0.22, 0.15], [0.5, 0.24, 0.36], [0.75, 0.18, 0.39], [1, 0.14, 0.30]];

/** From one place to another, with [speed] ways a second at the start: how long, and the handles. */
function toRest(speed) {
    const w = Math.clamp(speed, REST, 2 * REST), u = Math.clamp(speed / w, -1, 1);
    const i = Math.max(1, HANDLES.findIndex(h => h[0] >= u)), [[u0, a0, b0], [u1, a1, b1]] = [HANDLES[i - 1], HANDLES[i]];
    const k = (u - u0) / (u1 - u0), a = a0 + (a1 - a0) * k, b = b0 + (b1 - b0) * k;
    return [SWINGS / w * 1000, new Graphene.Point({x: a, y: a * u * SWINGS}), new Graphene.Point({x: b, y: 1})];
}

export class Glide {
    #changes = new InjectionManager();
    #following = new Map();         // tracker -> {x, v, clock}
    #speed = 0;                     // of the picture when the fingers left it, and where that was
    #from = 0;
    #picture = 0;                   // the time of one, in ms

    constructor() {
        const self = this, tracker = SwipeTracker.prototype;
        this.#changes.overrideMethod(tracker, '_updateGesture', original => function (delta, distance) {
            // A finger on the screen goes the distance of the picture itself, a touchpad has one of its own.
            if (this._state !== SCROLLING || distance === this._distance)
                return original.call(this, delta, distance);
            // Where the fingers are is only the aim.
            const f = self.#follow(this);
            this._progress = Math.clamp(this._progress + delta / distance, ...this._getBounds(this._initialProgress));
            if (!f.clock.is_playing())
                f.clock.start();
        });
        this.#changes.overrideMethod(tracker, '_endGesture', original => function (velocity, distance, ...rest) {
            const f = self.#following.get(this);
            if (f && this._state === SCROLLING)
                this._progress = f.x;
            self.#from = this._progress;
            self.#speed = f ? f.v : velocity / distance * 1000;
            self.#picture = f?.picture ?? 0;
            original.call(this, velocity, distance, ...rest);
        });
        this.#changes.overrideMethod(tracker, '_reset', original => function () {
            self.#leave(this);
            original.call(this);
        });

        // They are told after GNOME's own part, which has started its animations by then.
        const controls = Main.overview._overview.controls, animation = Main.wm._workspaceAnimation;
        this.#ends(animation._swipeTracker, () => animation._switchData?.monitors.map(m => m.get_transition('progress')) ?? []);
        this.#ends(Main.overview._swipeTracker, () => [controls._stateAdjustment.get_transition('value')]);
        this.#ends(controls._workspacesDisplay._swipeTracker, () => [controls._workspaceAdjustment.get_transition('value')]);
        this.#ends(controls._appDisplay._swipeTracker, () => [controls._appDisplay._adjustment.get_transition('value')]);
    }

    destroy() {
        for (const t of [...this.#following.keys()])
            this.#leave(t);
        for (const t of this.#told)
            t.disconnectObject(this);
        this.#changes.clear();
    }

    #told = [];
    #ends(tracker, transitions) {
        this.#told.push(tracker);
        tracker.connectObject('end', (_, duration, target) => {
            if (duration <= 0 || target === this.#from)
                return;
            const [ms, start, end] = toRest(this.#speed / (target - this.#from));
            for (const t of transitions()) {
                t?.set_duration(ms);
                t?.set_cubic_bezier_progress(start, end);
                t?.advance(this.#picture);      // its first picture would be the last one again, a stop just then
            }
        }, this);
    }

    #follow(tracker) {
        const known = this.#following.get(tracker);
        if (known)
            return known;
        const f = {x: tracker._progress, v: 0, picture: 0};
        f.clock = new Clutter.Timeline({actor: global.stage, duration: 1000, repeat_count: -1});
        f.clock.connect('new-frame', () => {
            const since = Math.min(f.clock.get_delta(), 50);
            f.picture = since || f.picture;
            for (let ms = since; ms > 0; ms--) {
                f.v += (FOLLOW * FOLLOW * (tracker._progress - f.x) - 2 * DAMPING * FOLLOW * f.v) / 1000;
                f.x += f.v / 1000;
            }
            if (Math.abs(tracker._progress - f.x) < 1e-4 && Math.abs(f.v) < 1e-3) {
                f.x = tracker._progress;
                f.v = 0;
                f.clock.stop();
            }
            // The tight spring swings a little too far, but nothing is there past the last desktop.
            f.x = Math.clamp(f.x, ...tracker._getBounds(tracker._initialProgress));
            tracker.emit('update', f.x);
        });
        this.#following.set(tracker, f);
        return f;
    }

    #leave(tracker) {
        this.#following.get(tracker)?.clock.stop();
        this.#following.delete(tracker);
    }
}
