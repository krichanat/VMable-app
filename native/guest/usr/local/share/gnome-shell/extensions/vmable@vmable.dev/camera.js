/*
 * GNOME's Camera cannot zoom. The app can: it has the camera, and shows Google's kind of zoom bar over the picture (the app's
 * end is Cameras.kt). It only has to know where that picture is. That is while the Camera's window is the one in use and
 * nothing of GNOME's, and no menu of its own, is over it.
 */
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import Meta from 'gi://Meta';
import Shell from 'gi://Shell';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const CAMERA = 'org.gnome.Snapshot';
const HEADER = 47;                  // Adwaita's title bars

export class CameraWindow {
    #tell;
    #window = null;
    #held = false;                  // it is being moved, or made larger or smaller
    #menus = new Set();             // of its own, that are open now
    #last = '';
    #apps = Shell.AppSystem.get_default();
    #open = 0;

    /**
     * @param app the app's name on the session's bus
     * @param tell calls a method of the app. "Running": whether the Camera is; "Picture" gets parts of the screen: the window's left, top, right and lower edge, and what the Camera's own buttons leave
     * of it: up to where to the right, how far down, how far down while it records, and from where on: its title bar is over the picture. All 0: there is no picture to see
     */
    constructor(app, tell) {
        this.#tell = tell;
        this.#apps.connectObject('app-state-changed', (_, changed) => { if (changed.id === `${CAMERA}.desktop`) this.#runs(); }, this);
        this.#open = Gio.DBus.session.signal_subscribe(app, 'com.vmable.Camera', 'Open', '/com/vmable/Camera', null, Gio.DBusSignalFlags.NONE,
            (...signal) => open(signal[5].deepUnpack()[0]));
        this.#runs();
        global.display.connectObject(
            'notify::focus-window', () => this.#look(),
            'window-created', (_, window) => this.#opened(window),
            'grab-op-begin', (_, window) => { this.#held = window === this.#window; this.#say(); },
            'grab-op-end', () => { this.#held = false; this.#say(); }, this);
        Main.overview.connectObject('showing', () => this.#say(), 'hidden', () => this.#say(), this);
        Main.layoutManager.connectObject('monitors-changed', () => this.#say(), this);
        this.#look();
    }

    destroy() {
        this.#apps.disconnectObject(this);
        Gio.DBus.session.signal_unsubscribe(this.#open);
        global.display.disconnectObject(this);
        Main.overview.disconnectObject(this);
        Main.layoutManager.disconnectObject(this);
        this.#window?.disconnectObject(this);
        this.#window = null;
        for (const menu of this.#menus) menu.disconnectObject(this);
        this.#menus.clear();
        this.#say();
    }

    /** The app's buttons are drawn over all of Ubuntu, so they give way to a menu. A line of help (a tooltip) does not count. */
    #opened(window) {
        if (window.get_wm_class() !== CAMERA && window.get_transient_for()?.get_wm_class() !== CAMERA) return;
        if (window.window_type === Meta.WindowType.NORMAL || window.window_type === Meta.WindowType.TOOLTIP) return;
        this.#menus.add(window);
        window.connectObject('unmanaged', () => { this.#menus.delete(window); this.#say(); }, 'size-changed', () => this.#say(), this);
        this.#say();
    }

    /** Once more, to an app that was not there yet. */
    again() {
        this.#last = '';
        this.#runs();
        this.#say();
    }

    #runs() {
        const camera = this.#apps.lookup_app(`${CAMERA}.desktop`);
        this.#tell('Running', '(b)', [!!camera && camera.state !== Shell.AppState.STOPPED]);
    }

    #look() {
        const window = global.display.focus_window;
        const camera = window?.get_wm_class() === CAMERA && window.window_type === Meta.WindowType.NORMAL ? window : null;
        if (camera !== this.#window) {
            this.#window?.disconnectObject(this);
            this.#window = camera;
            camera?.connectObject('position-changed', () => this.#say(), 'size-changed', () => this.#say(), this);
        }
        this.#say();
    }

    #say() {
        let at = [0, 0, 0, 0, 0, 0, 0, 0];
        const menu = [...this.#menus].some(one => one.get_frame_rect().height > 60);
        if (this.#window && !this.#held && !menu && !Main.overview.visible) {
            const {width: w, height: h} = global.stage;
            const {x, y, width, height} = this.#window.get_frame_rect();
            const {right, below, recording} = buttons(width, height, sideways());
            at = [x / w, y / h, (x + width) / w, (y + height) / h, (x + width - right) / w, (y + height - below) / h, (y + height - recording) / h, (y + HEADER) / h];
        }
        if (`${at}` === this.#last || !at.every(Number.isFinite)) return;
        this.#last = `${at}`;
        this.#tell('Picture', '(dddddddd)', at);
    }
}

/** A photo, in Ubuntu's image viewer. */
function open(path) {
    const file = Gio.File.new_for_path(path);
    if (!file.has_prefix(Gio.File.new_for_path(GLib.get_home_dir()))) return;
    Gio.AppInfo.launch_default_for_uri_async(file.get_uri(), global.create_app_launch_context(0, -1), null, (_, result) => {
        try { Gio.AppInfo.launch_default_for_uri_finish(result); } catch (e) { logError(e, 'VMable: a photo'); }
    });
}

/** Whether /usr/local/bin/snapshot could give a low and wide window its buttons at the right. */
function sideways() {
    try { return Gio.File.new_for_path(`${GLib.get_user_cache_dir()}/vmable/camera.ui`).query_info('standard::size', 0, null).get_size() > 0; } catch { return false; }
}

/**
 * The room that the Camera's own buttons take in its window. They are at the right, or below in one that is small or nearly square;
 * while it records, the time is above the lower edge or above them (camera.ui and style.css of gnome-snapshot 50). [sideways]: a
 * small one that is wide has them at the right as well.
 */
export function buttons(width, height, sideways = false) {
    const square = width * 3 <= height * 4;
    const below = height > 400 && (square || height <= 600 && !sideways) || square && width <= 500;
    if (!below) return {right: 88, below: 0, recording: 72};
    return width <= 500 ? {right: 0, below: 92, recording: 210} : {right: 0, below: 148, recording: 148};
}
