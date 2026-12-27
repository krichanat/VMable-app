/*
 * A finger that drags a window or an icon in the shell can be taken back: by the app, which makes a mouse of it (Fingers.kt),
 * or by Android, for a gesture of its own. GNOME 51 ends a drag only when the finger lifts (_onEvent in dnd.js). So the
 * drag went on without a finger, held all input, and nothing could be tapped until somebody pressed Esc. Here it ends as with Esc.
 */
import Clutter from 'gi://Clutter';
import St from 'gi://St';

import {InjectionManager} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as DND from 'resource:///org/gnome/shell/ui/dnd.js';

export class Drags {
    #changes = new InjectionManager();

    constructor() {
        const any = new St.Widget();        // the class is not exported, but what it makes knows it
        const draggable = Object.getPrototypeOf(DND.makeDraggable(any));
        any.destroy();
        this.#changes.overrideMethod(draggable, '_onEvent', original => function (actor, event) {
            if (event.type() !== Clutter.EventType.TOUCH_CANCEL)
                return original.call(this, actor, event);
            const sprite = actor.get_context().get_backend().get_sprite(global.stage, event);
            if (sprite === this._sprite && !this._animationInProgress)
                this._cancelDrag(event.get_time());
            return Clutter.EVENT_PROPAGATE;
        });
    }

    destroy() { this.#changes.clear(); }
}
