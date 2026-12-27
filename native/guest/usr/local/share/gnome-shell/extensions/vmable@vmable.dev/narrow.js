/*
 * The bar at the top on a phone that is held upright. GNOME gives the clock the middle and each side half of what is left, which
 * there is too little: the end of the right side, with the menu for Wi-Fi, sound and power, was outside the screen. As in GNOME's
 * version for phones the clock goes to the left then. What other programs show moves to the middle, the menu has the right side
 * to itself, and stylesheet.css puts everything closer together.
 */
import GLib from 'gi://GLib';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const NARROW = 600;                 // points; a phone upright has some 430, the narrowest tablet 740
const CLASS = 'vmable-narrow';

export class Narrow {
    constructor() {
        this._moved = [];           // [actor, the box it belongs in], in the order they stood in
        Main.layoutManager.connectObject('monitors-changed', () => this._look(), this);
        Main.panel._rightBox.connectObject('child-added', () => this._later(), this);
        this._later();              // the extensions that come after this one have their icons by then
    }

    destroy() {
        Main.layoutManager.disconnectObject(this);
        Main.panel._rightBox.disconnectObject(this);
        if (this._idle) GLib.source_remove(this._idle);
        this._idle = 0;
        this._widen();
    }

    _later() {
        this._idle ||= GLib.idle_add(GLib.PRIORITY_DEFAULT_IDLE, () => { this._idle = 0; this._look(); return GLib.SOURCE_REMOVE; });
    }

    _look() {
        const width = Main.layoutManager.primaryMonitor?.width;
        if (!width) return;
        if (width >= NARROW) return this._widen();
        const {_leftBox: left, _centerBox: middle, _rightBox: right, statusArea} = Main.panel;
        Main.panel.add_style_class_name(CLASS);
        this._move(statusArea.dateMenu?.container, left);
        const menu = statusArea.quickSettings?.container;
        for (const item of right.get_children()) if (item !== menu) this._move(item, middle);
    }

    _move(item, to) {
        const from = item?.get_parent();
        if (!from || from === to) return;
        this._moved.push([item, from]);
        item.connectObject('destroy', () => { this._moved = this._moved.filter(([i]) => i !== item); }, this);
        from.remove_child(item);
        to.add_child(item);
    }

    _widen() {
        Main.panel.remove_style_class_name(CLASS);
        const moved = this._moved;
        this._moved = [];
        const next = new Map();     // they stood before what stayed
        for (const [item, box] of moved) {
            item.disconnectObject(this);
            item.get_parent()?.remove_child(item);
            const at = next.get(box) ?? 0;
            box.insert_child_at_index(item, at);
            next.set(box, at + 1);
        }
    }
}
