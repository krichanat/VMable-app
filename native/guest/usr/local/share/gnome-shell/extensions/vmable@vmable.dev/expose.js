/*
 * Three fingers as on a MacBook. GNOME has the gestures: sideways to the next workspace, up to all windows. This adds the way
 * down: it shows the windows of the program in front, from all workspaces.
 */
import Meta from 'gi://Meta';
import Shell from 'gi://Shell';

import {InjectionManager} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import {Workspace} from 'resource:///org/gnome/shell/ui/workspace.js';

const ICONS = 'com.rastersoft.ding';        // Ubuntu's desktop icons: a maximized window at first
const isPlain = w => w.window_type === Meta.WindowType.NORMAL && !w.skip_taskbar && !w.on_all_workspaces && !w.get_transient_for() &&
    w.get_wm_class() !== ICONS;
const appOf = w => Shell.WindowTracker.get_default().get_window_app(w);

export class Expose {
    #changes = new InjectionManager();
    #down = false;              // the overview was opened by a swipe down
    #app = null;                // and shows the windows of this program; null: all, as always

    constructor() {
        const self = this;
        const tracker = Main.overview._swipeTracker;    // three fingers, up and down
        this.#changes.overrideMethod(tracker, '_beginGesture', original => function (x, y) {
            const fingers = this._panGesture;
            if (!Main.overview.visible) {
                self.#down = fingers.get_n_points() > 0 && fingers.get_centroid().y > y;
                self.#app = self.#down ? self.#front() : null;
            }
            original.call(this, x, y);
        });
        // The way that opened it goes on opening it, the other way closes it, and the app grid does not follow.
        this.#changes.overrideMethod(tracker, '_getGestureDirFactor', original => function () {
            return self.#down ? 1 : original.call(this);
        });
        this.#changes.overrideMethod(tracker, 'confirmSwipe', original => function (distance, points, ...rest) {
            original.call(this, distance, self.#down ? points.slice(0, 2) : points, ...rest);
        });
        this.#changes.overrideMethod(Workspace.prototype, '_isMyWindow', original => function (w) {
            return self.#app ? this.metaWorkspace?.active && w.get_monitor() === this.monitorIndex && appOf(w) === self.#app : original.call(this, w);
        });
        // One chosen there may be on another workspace than the one that shows it.
        this.#changes.overrideMethod(Workspace.prototype, '_onCloneSelected', original => function (clone, time) {
            if (self.#app) Main.activateWindow(clone.metaWindow, time);
            else original.call(this, clone, time);
        });
        Main.overview.connectObject('hidden', () => this.#end(), this);
    }

    destroy() {
        Main.overview.disconnectObject(this);
        this.#changes.clear();
        this.#end();
    }

    /** Not simply the one with the focus: the fingers may have come down on the desktop. */
    #front() {
        const windows = global.display.get_tab_list(Meta.TabList.NORMAL, global.workspace_manager.get_active_workspace());
        const w = windows.find(o => isPlain(o) && !o.minimized);
        return w ? appOf(w) : null;
    }

    #end() {
        this.#down = false;
        this.#app = null;
    }
}
