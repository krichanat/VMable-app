/*
 * Two places where GNOME Shell keeps the user waiting.
 *
 * Power off and restart: before the question comes up, the shell asks GNOME Software whether an update is to be installed on the way
 * down (_getUpdateState in ui/endSessionDialog.js). Software is not running then, so the question waits until it has started.
 * Such updates need systemd to start the machine into a mode of its own, which there is none of here, so nothing is asked.
 *
 * The bar in the middle of the screen for brightness and volume: each new value starts a movement of 100 ms towards it. While a slider is
 * dragged a new one comes with every picture, so the bar is always behind. Then it goes along at once; single steps, as
 * from a key, move as GNOME made them.
 */
import GLib from 'gi://GLib';

import {InjectionManager} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import {OsdWindow} from 'resource:///org/gnome/shell/ui/osdWindow.js';

const DRAGGED = 120_000;        // µs between two values

export class Waits {
    #changes = new InjectionManager();

    constructor() {
        if (Main.endSessionDialog)
            this.#changes.overrideMethod(Main.endSessionDialog, '_getUpdateState', () => async () => 'unknown');
        this.#changes.overrideMethod(OsdWindow.prototype, 'setLevel', setLevel => function (value) {
            const now = GLib.get_monotonic_time();
            const dragged = this.visible && value != null && now - (this._vmableLevelAt ?? 0) < DRAGGED;
            this._vmableLevelAt = now;
            if (!dragged) return setLevel.call(this, value);
            this._level.remove_transition('value');
            this._level.visible = true;
            this._level.value = value;
            this._updateBoxVisibility();
        });
    }

    destroy() { this.#changes.clear(); }
}
