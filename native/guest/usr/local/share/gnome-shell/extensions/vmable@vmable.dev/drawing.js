/*
 * Whether the window in use belongs to a program for drawing or for writing by hand. There the pen is one of a drawing tablet, with
 * pressure and tilt; elsewhere it scrolls and taps like a finger (the app's end is InputRouter.kt).
 */
import Shell from 'gi://Shell';

const KINDS = ['2DGraphics', '3DGraphics', 'RasterGraphics', 'VectorGraphics', 'Art'];
const NOT = ['Viewer', 'Photography', 'Scanning'];           // they show pictures
const NOTES = /xournal|rnote|saber|stylus|openboard|krita|gimp|inkscape|mypaint|drawing|blender|pinta|scribus|write$/i;

export class Drawing {
    #tell;
    #last = null;

    constructor(tell) {
        this.#tell = tell;
        global.display.connectObject('notify::focus-window', () => this.look(), this);
    }

    destroy() { global.display.disconnectObject(this); }

    /** Once more, to an app that was not there yet. */
    again() { this.#last = null; this.look(); }

    look() {
        const window = global.display.focus_window;
        const app = window ? Shell.WindowTracker.get_default().get_window_app(window) : null;
        const kinds = app?.get_app_info()?.get_categories()?.split(';') ?? [];
        const now = NOTES.test(app?.get_id()?.replace(/\.desktop$/, '') ?? '') ||
            kinds.some(k => KINDS.includes(k)) && !kinds.some(k => NOT.includes(k));
        if (now === this.#last) return;
        this.#last = now;
        this.#tell('Drawing', '(b)', [now]);
    }
}
