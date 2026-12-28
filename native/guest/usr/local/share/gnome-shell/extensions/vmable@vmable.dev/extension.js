/*
 * VMable's part inside GNOME Shell: three fingers (expose.js, glide.js), drags that lose their finger (drags.js), the bar on a phone
 * (narrow.js), the clipboard, notifications and files that Android and Ubuntu share (together.js), where the Camera's picture is
 * (camera.js), whether the pen draws (drawing.js), extensions that the app has just installed (looks.js), the login page (login.js),
 * the touchpad's zones (mapping.js), two waits of the shell's own (waits.js), and here Android's on-screen keyboard for Ubuntu's text fields (the app's end is TextInput.kt).
 *
 * What it types comes in here and is entered the way GNOME's own on-screen keyboard does it (KeyboardController in
 * ui/keyboard.js): a text field gets text, whatever layout is chosen; a program without one gets keys. The other way
 * round the app hears when a field wants a keyboard, what for, and where its caret is.
 */
import Clutter from 'gi://Clutter';
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import IBus from 'gi://IBus';

import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as IBusManager from 'resource:///org/gnome/shell/misc/ibusManager.js';
import {DBusSenderChecker} from 'resource:///org/gnome/shell/misc/util.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';

import {CameraWindow} from './camera.js';
import {Drags} from './drags.js';
import {Expose} from './expose.js';
import {Glide} from './glide.js';
import {showLoginPage, stayWhileLocked} from './login.js';
import {Looks} from './looks.js';
import {Mapping} from './mapping.js';
import {Drawing} from './drawing.js';
import {Narrow} from './narrow.js';
import {Together} from './together.js';
import {Waits} from './waits.js';

const APP = 'com.vmable.Desktop';
const TYPING = `<node><interface name="com.vmable.Typing">
  <method name="Commit"><arg type="s" direction="in" name="text"/></method>
  <method name="Compose"><arg type="s" direction="in" name="text"/></method>
</interface></node>`;

export default class VMable extends Extension {
    constructor(metadata) {
        super(metadata);
        stayWhileLocked(this.uuid);
    }

    enable() {
        showLoginPage();
        this._keys = global.stage.context.get_backend().get_default_seat()
            .create_virtual_device(Clutter.InputDeviceType.KEYBOARD_DEVICE);
        this._onlyApp = new DBusSenderChecker([APP]);       // no other program may type into this one's window
        this._typing = Gio.DBusExportedObject.wrapJSObject(TYPING, this);
        this._typing.export(Gio.DBus.session, '/com/vmable/Typing');

        Main.inputMethod.connectObject(
            'input-panel-state', (_, state) => this._want(state),
            'cursor-location-changed', (_, {origin, size}) => this._caret(origin.x, origin.y, size.width, size.height), this);
        // X11 programs tell IBus about their text fields, not the shell. GNOME hears of it, but opens no keyboard for them.
        this._ibus = IBusManager.getIBusManager();
        this._ibus.connectObject(
            'focus-in', () => this._x11Field(true),
            'focus-out', () => this._x11Field(false),
            'set-cursor-location', (_, r) => { if (this._x11) this._caret(r.x, r.y, r.width, r.height); }, this);

        this._mouse = new Gio.Settings({schema_id: 'org.gnome.desktop.peripherals.mouse'});
        this._mouse.connectObject('changed::natural-scroll', () => this._wheel(), this);

        this._keymap = global.stage.context.get_backend().get_default_seat().get_keymap();
        this._keymap.connectObject('state-changed', () => this._capsLock(), this);
        this._layouts = new Gio.Settings({schema_id: 'org.gnome.desktop.input-sources'});
        this._layouts.connectObject('changed::xkb-options', () => this._capsLock(), this);
        this._camera = new CameraWindow(APP, (method, type, args) => this._call('Camera', method, type, args));
        this._drawing = new Drawing((method, type, args) => this._tell(method, type, args));
        // How things stand now, as soon as the app is there to hear it: that may be after the shell has started.
        this._app = Gio.bus_watch_name(Gio.BusType.SESSION, APP, Gio.BusNameWatcherFlags.NONE, () => { this._wheel(); this._capsLock(); this._camera.again(); this._drawing.again(); this._together?.again(); this._mapping?.again(); }, null);

        this._expose = new Expose();
        this._glide = new Glide();
        this._narrow = new Narrow();
        this._drags = new Drags();
        this._looks = new Looks();
        this._together = new Together((method, type, args) => this._call('Together', method, type, args), call => this._onlyApp.checkInvocation(call));
        this._waits = new Waits();
        this._mapping = new Mapping((method, type, args) => this._call('Mapping', method, type, args), call => this._onlyApp.checkInvocation(call));
    }

    disable() {
        Main.inputMethod.disconnectObject(this);
        this._ibus.disconnectObject(this);
        Gio.bus_unwatch_name(this._app);
        this._mouse.disconnectObject(this);
        this._keymap.disconnectObject(this);
        this._layouts.disconnectObject(this);
        this._typing.unexport();
        this._onlyApp.destroy();
        this._keys.run_dispose();
        this._glide.destroy();
        this._expose.destroy();
        this._narrow.destroy();
        this._drags.destroy();
        this._camera.destroy();
        this._drawing.destroy();
        this._looks.destroy();
        this._together.destroy();
        this._mapping.destroy();
        this._waits.destroy();
        this._keymap = this._layouts = this._mouse = this._ibus = this._typing = this._onlyApp = this._keys = this._expose = this._glide = this._narrow = this._drags = this._drawing = this._camera = this._looks = this._together = this._mapping = this._waits = null;
        this._x11 = this._composing = false;
    }

    // ---- from the app

    CommitAsync([text], call) { return this._answer(call, () => this._commit(text)); }
    ComposeAsync([text], call) { return this._answer(call, () => this._compose(text)); }

    /**
     * The app waits for the answer before it sends more. mutter tells the program that the text is complete only when it has
     * nothing else to do (defer_done in meta-wayland-text-input.c), and of two texts before that the program keeps the
     * second alone. So the answer comes after that.
     */
    async _answer(call, what) {
        try {
            await this._onlyApp.checkInvocation(call);
            what();
            GLib.idle_add(GLib.PRIORITY_DEFAULT + 2, () => { call.return_value(null); return GLib.SOURCE_REMOVE; });
        } catch (e) {
            call.return_error_literal(Gio.DBusError, Gio.DBusError.FAILED, e.message);
        }
    }

    _commit(text) {
        if (Main.inputMethod.currentFocus) {
            this._compose('');
            Main.inputMethod.commit(text);
        } else if (this._x11) {
            this._ibus._panelService.commit_text(IBus.Text.new_from_string(text));      // as IBus's own emoji window does
        } else {
            for (const letter of text) {
                for (const state of [Clutter.KeyState.PRESSED, Clutter.KeyState.RELEASED])
                    this._keys.notify_keyval(GLib.get_monotonic_time(), Clutter.unicode_to_keysym(letter.codePointAt(0)), state);
            }
        }
    }

    /** A word that is not finished: the field shows it underlined and takes it back again. */
    _compose(text) {
        if (!Main.inputMethod.currentFocus || !text && !this._composing) return;
        this._composing = text !== '';
        const end = [...text].length;
        Main.inputMethod.set_preedit_text(text || null, end, end, Clutter.PreeditResetMode.CLEAR);
    }

    // ---- to the app

    _want(state) { this._tell('Want', '(uu)', [state, Main.inputMethod.contentPurpose]); }

    _caret(x, y, width, height) {
        const {width: w, height: h} = global.stage;
        const at = [x / w, y / h, width / w, height / h];
        if (at.every(Number.isFinite)) this._tell('Caret', '(dddd)', at);        // a window that is not shown yet has no place
    }

    /** Two fingers are a wheel to GNOME, and this setting turns that round too: the app sends it the other way then. */
    _wheel() { this._tell('Wheel', '(b)', [this._mouse.get_boolean('natural-scroll')]); }

    /** A keyboard on the table has a Caps Lock of its own, with a light: the app keeps ours like it. 2: here the key does something else. */
    _capsLock() {
        const other = this._layouts.get_strv('xkb-options').some(o => o.includes('caps'));
        this._tell('CapsLock', '(u)', [other ? 2 : this._keymap.get_caps_lock_state() ? 1 : 0]);
    }

    _tell(method, type, args) { this._call('Keyboard', method, type, args); }

    _call(what, method, type, args) {
        Gio.DBus.session.call(APP, `/com/vmable/${what}`, `com.vmable.${what}`, method, new GLib.Variant(type, args), null,
            Gio.DBusCallFlags.NO_AUTO_START, -1, null, null);
    }

    _x11Field(focused) {
        const had = this._x11;
        const other = Main.inputMethod.currentFocus !== null;       // a field of the shell or of a Wayland program has it now
        this._x11 = focused && !other;
        if (this._x11 && Main.keyboard._lastDeviceIsTouchscreen()) {
            Main.keyboard.open(Main.layoutManager.focusIndex);
            this._want(Clutter.InputPanelState.ON);
        } else if (had && !this._x11 && !other) {
            Main.keyboard.close();
            this._want(Clutter.InputPanelState.OFF);
        }
    }
}
