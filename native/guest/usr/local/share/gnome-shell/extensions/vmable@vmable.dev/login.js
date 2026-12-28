/*
 * The login page, as the app asks for it (VMABLE_LOGIN, LinuxSession.kt): after a log out, and at the start if there is a password.
 * "password": it has to be given; "open": there is none, and a touch opens the desktop. It is GNOME's own lock screen, over a desktop
 * that is new and empty. The app checks the password (DisplayManager.kt).
 *
 * GNOME ends the extensions of its session mode while the screen is locked. This one has to stay: without it Android's keyboard would
 * not come for the password.
 */
import Clutter from 'gi://Clutter';
import Cogl from 'gi://Cogl';
import GLib from 'gi://GLib';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';

export function stayWhileLocked(uuid) {
    const all = Main.extensionManager, own = Object.getPrototypeOf(all)._getModeExtensions;
    all._getModeExtensions = function () {
        const list = own.call(this);
        return Main.sessionMode.isLocked && !list.includes(uuid) ? [...list, uuid] : list;
    };
}

export function showLoginPage() {
    const wanted = GLib.getenv('VMABLE_LOGIN');
    GLib.unsetenv('VMABLE_LOGIN');                  // once, and not for the programs that the shell starts
    const shield = Main.screenShield;
    if (!wanted || !shield) return;
    // Not lock(): that does nothing for those who have turned the lock screen off.
    const show = () => {
        shield._becomeModal();
        shield.activate(false);
        shield._setLocked(true);                    // also without a password: else waking the screen would open the desktop
        shield._wakeUpScreen();                     // a lock turns the screen dark, but here somebody is waiting
        if (wanted === 'password') shield._activateDialog();
    };
    if (!Main.layoutManager._startingUp) return show();
    // Until then nobody should see the desktop.
    const cover = new Clutter.Actor({background_color: new Cogl.Color({red: 0, green: 0, blue: 0, alpha: 255})});
    cover.add_constraint(new Clutter.BindConstraint({source: global.stage, coordinate: Clutter.BindCoordinate.ALL}));
    global.stage.add_child(cover);
    const id = Main.layoutManager.connect('startup-complete', () => {
        Main.layoutManager.disconnect(id);
        try { show(); } finally { cover.destroy(); }
    });
}
