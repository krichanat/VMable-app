/*
 * The touchpad's zones (the app's end is Mapping.kt): their switch among GNOME's quick settings, which program is in use, and what a
 * zone can do that no key does. Nothing here shows anything on the screen besides what was asked for: volume and brightness change
 * without GNOME's bubble.
 * Also here, as it hangs on the same bar: where the mobile network's signal (signal.js) goes.
 */
import Clutter from 'gi://Clutter';
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import GObject from 'gi://GObject';
import Meta from 'gi://Meta';
import Shell from 'gi://Shell';
import St from 'gi://St';

import * as AppFavorites from 'resource:///org/gnome/shell/ui/appFavorites.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as PopupMenu from 'resource:///org/gnome/shell/ui/popupMenu.js';
import {QuickMenuToggle, SystemIndicator} from 'resource:///org/gnome/shell/ui/quickSettings.js';
import * as Screenshot from 'resource:///org/gnome/shell/ui/screenshot.js';
import {getInputSourceManager} from 'resource:///org/gnome/shell/ui/status/keyboard.js';
import {getMixerControl} from 'resource:///org/gnome/shell/ui/status/volume.js';
import * as SystemActions from 'resource:///org/gnome/shell/misc/systemActions.js';

import {Signal} from './signal.js';

const PATH = '/com/vmable/Mapping';
const MAPPING = `<node><interface name="com.vmable.Mapping">
  <method name="Show"><arg type="s" direction="in"/><arg type="b" direction="in"/><arg type="a(ssb)" direction="in"/></method>
  <method name="Run"><arg type="s" direction="in"/></method>
  <method name="Slide"><arg type="s" direction="in"/><arg type="d" direction="in"/></method>
  <method name="Signal"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="ai" direction="in"/><arg type="i" direction="in"/></method>
</interface></node>`;
const WM = 'org.gnome.desktop.wm.keybindings';
const SHELL = 'org.gnome.shell.keybindings';
const MUTTER = 'org.gnome.mutter.keybindings';
const A11Y = 'org.gnome.desktop.a11y.applications';
const LOOK = 'org.gnome.desktop.interface';

const MappingToggle = GObject.registerClass(
class VMableMappingToggle extends QuickMenuToggle {
    _init() { super._init({iconName: 'input-touchpad-symbolic', toggleMode: false}); }
});

const MappingIndicator = GObject.registerClass(
class VMableMappingIndicator extends SystemIndicator {});

export class Mapping {
    #tell;
    #program = null;
    #settings = new Map();
    #keys;

    constructor(tell, check) {
        this.#tell = tell;
        this._check = check;
        this.#keys = global.stage.context.get_backend().get_default_seat().create_virtual_device(Clutter.InputDeviceType.KEYBOARD_DEVICE);
        this._bus = Gio.DBusExportedObject.wrapJSObject(MAPPING, this);
        this._bus.export(Gio.DBus.session, PATH);
        this._toggle = new MappingToggle();
        this._toggle.visible = false;
        this._toggle.connect('clicked', () => this.#tell('Switch', '(b)', [!this._toggle.checked]));
        this._zones = new PopupMenu.PopupMenuSection();
        this._toggle.menu.addMenuItem(this._zones);
        this._indicator = new MappingIndicator();
        this._indicator.quickSettingsItems.push(this._toggle);
        Main.panel.statusArea.quickSettings.addExternalIndicator(this._indicator);
        global.display.connectObject('notify::focus-window', () => this.#look(), this);
    }

    destroy() {
        global.display.disconnectObject(this);
        this._bus.unexport();
        this._toggle.destroy();
        this._indicator.destroy();
        this._signal?.destroy();
        this.#keys.run_dispose();
    }

    /** To an app that has just come. */
    again() { this.#program = null; this.#look(); this.#tell('Ready', '()', []); }

    #look() {
        const window = global.display.focus_window;
        const id = window ? Shell.WindowTracker.get_default().get_window_app(window)?.get_id() ?? '' : '';
        if (id !== this.#program) this.#tell('Program', '(s)', [this.#program = id]);
    }

    // ---- from the app

    ShowAsync([title, on, zones], call) { this.#answer(call, () => this.#show(title, on, zones)); }
    RunAsync([what], call) { this.#answer(call, () => this.#run(what)); }
    SlideAsync([what, by], call) { this.#answer(call, () => this.#slide(what, by)); }
    SignalAsync([what, more, bars, flow], call) { this.#answer(call, () => this.#mobile(what, more, bars, flow)); }

    async #answer(call, what) {
        try {
            await this._check(call);
            what();
            call.return_value(null);
        } catch (e) {
            call.return_error_literal(Gio.DBusError, Gio.DBusError.FAILED, e.message);
        }
    }

    #show(title, on, zones) {
        const active = on ? zones.filter(z => z[2]) : [];
        this._toggle.set({title, subtitle: active.map(z => z[1]).join(', ') || null, checked: active.length > 0, visible: zones.length > 0});
        this._toggle.menu.setHeader('input-touchpad-symbolic', title);
        // The menu may be open, with a finger on it: the switches stay the same ones for as long as the zones do.
        const same = this._ids?.join() === zones.map(z => z[0]).join();
        if (!same) {
            this._zones.removeAll();
            this._items = zones.map(([id, name, state]) => {
                const item = new PopupMenu.PopupSwitchMenuItem(name, state);
                item.connect('toggled', (_, to) => this.#tell('SwitchZone', '(sb)', [id, to]));
                this._zones.addMenuItem(item);
                return item;
            });
            this._ids = zones.map(z => z[0]);
        }
        zones.forEach(([, name, state], i) => { this._items[i].label.text = name; this._items[i].setToggleState(state); this._items[i].setSensitive(on); });
    }

    /** Instead of GNOME's own bars, which are there only while the device is online with them. */
    #mobile(what, more, bars, flow) {
        const network = Main.panel.statusArea.quickSettings._network;
        if (!network) return;
        if (!this._signal) {
            this._signal = new Signal({y_align: Clutter.ActorAlign.CENTER, style_class: 'vmable-signal'});
            network.insert_child_below(this._signal, network._primaryIndicator);
            const own = network._primaryIndicator;
            const hide = () => { if (this._signal.visible && own.icon_name?.startsWith('network-cellular')) own.visible = false; };
            own.connectObject('notify::visible', hide, 'notify::icon-name', hide, this._signal);
        }
        this._signal.show_signal(what, bars, flow);
        network._primaryIndicator.notify('icon-name');
        network._syncIndicatorsVisible();
        // Under "Mobile" itself GNOME writes the operator, as it does with the name of a Wi-Fi.
        network._modemToggle?.menu.setHeader('network-cellular-symbolic', _('Mobile Connections'), more || null);
    }

    #slide(what, by) {
        if (what === 'volume') return this.#volume(v => v + by);
        const scale = Main.brightnessManager.globalScale;
        if (scale) scale.value = Math.min(1, Math.max(0, scale.value + by));
    }

    #volume(how) {
        const mixer = getMixerControl(), sink = mixer.get_default_sink(), full = mixer.get_vol_max_norm();
        if (!sink) return;
        const now = sink.is_muted ? 0 : sink.volume / full, next = Math.min(1, Math.max(0, how(now)));
        if (next > 0 && sink.is_muted) sink.change_is_muted(false);
        sink.volume = next * full;
        sink.push_volume();
    }

    // ---- what a zone does

    #run(what) {
        // On a locked screen no more than its own buttons there could do.
        if (Main.sessionMode.isLocked && !/^shell:(volume|mic|brightness)-/.test(what)) return;
        if (what.startsWith('app:')) return this.#open(what.slice(4));
        const name = what.replace(/^shell:/, ''), numbered = /^(.*)-(\d+)$/.exec(name);
        if (numbered && this[`_${numbered[1]}`]) return this[`_${numbered[1]}`](Number(numbered[2]));
        const act = ACTIONS[name];
        if (!act) throw new Error(`no ${name}`);
        const window = global.display.focus_window;
        if (act.length > 1 && !window) return;       // it is about a window
        act(this, window);
    }

    /** What comes over the bus has no time of its own, and GNOME gives the focus to nothing that seems older than the last touch. */
    get now() { return global.display.get_current_time_roundtrip(); }

    settings(schema) {
        if (!this.#settings.has(schema)) this.#settings.set(schema, new Gio.Settings({schema_id: schema}));
        return this.#settings.get(schema);
    }
    flip(schema, key) { const s = this.settings(schema); s.set_boolean(key, !s.get_boolean(key)); }

    /** Presses the shortcut that the user has for it. False: there is none. */
    shortcut(schema, key) {
        for (const accelerator of this.settings(schema).get_strv(key)) {
            const [ok, keyval, , mods] = parse(accelerator);
            if (!ok) continue;
            const all = [...mods, keyval], time = GLib.get_monotonic_time();
            for (const k of all) this.#keys.notify_keyval(time, k, Clutter.KeyState.PRESSED);
            for (const k of all.reverse()) this.#keys.notify_keyval(time, k, Clutter.KeyState.RELEASED);
            return true;
        }
        return false;
    }

    #open(id) {
        const app = Shell.AppSystem.get_default().lookup_app(id);
        if (!app) return;
        Main.overview.hide();
        app.activate_full(-1, this.now);
    }
    openFor(info, ...others) {
        const ids = [info?.get_id(), ...others].filter(id => id && Shell.AppSystem.get_default().lookup_app(id));
        if (ids.length) this.#open(ids[0]);
    }

    _app(n) { const app = AppFavorites.getAppFavorites().getFavorites()[n - 1]; if (app) { Main.overview.hide(); app.activate_full(-1, this.now); } }
    '_new-window'(n) { const app = AppFavorites.getAppFavorites().getFavorites()[n - 1]; if (app) { Main.overview.hide(); app.open_new_window(-1); } }
    _workspace(n) { this.go(global.workspace_manager.get_workspace_by_index(n - 1)); }
    '_move-to-workspace'(n) { this.take(global.display.focus_window, global.workspace_manager.get_workspace_by_index(n - 1)); }

    go(workspace) { if (workspace && !workspace.active) workspace.activate(this.now); }
    take(window, workspace) {
        if (!window || !workspace || window.is_always_on_all_workspaces()) return;
        window.change_workspace(workspace);
        workspace.activate_with_focus(window, this.now);
    }
    beside(way) { return global.workspace_manager.get_active_workspace().get_neighbor(Meta.MotionDirection[way]); }
    last() { return global.workspace_manager.get_workspace_by_index(global.workspace_manager.n_workspaces - 1); }

    /** [x], [y]: 0 at the left or top, 1 at the right or bottom, undefined: stays. */
    place(window, x, y) {
        if (!window.allows_move()) return;
        if (window.is_maximized()) window.unmaximize();
        const area = window.get_work_area_current_monitor(), at = window.get_frame_rect();
        window.move_frame(true, x === undefined ? at.x : area.x + Math.round((area.width - at.width) * x),
            y === undefined ? at.y : area.y + Math.round((area.height - at.height) * y));
    }
    half(window, right) {
        if (this.shortcut(MUTTER, right ? 'toggle-tiled-right' : 'toggle-tiled-left') || !window.allows_resize()) return;
        const area = window.get_work_area_current_monitor(), width = Math.floor(area.width / 2);
        window.unmaximize();
        window.move_resize_frame(true, area.x + (right ? width : 0), area.y, width, area.height);
    }
    toMonitor(window, way) {
        const to = global.display.get_monitor_neighbor_index(window.get_monitor(), Meta.DisplayDirection[way]);
        if (to >= 0) window.move_to_monitor(to);
    }
    maximize(window, flag) {
        if (window.get_maximize_flags() & flag) window.set_unmaximize_flags(flag); else window.set_maximize_flags(flag);
    }
    /** The other windows of this workspace, in the order in which they stand. */
    next(by, ofApp = false) {
        const tracker = Shell.WindowTracker.get_default(), here = global.workspace_manager.get_active_workspace();
        const now = global.display.focus_window, app = now && tracker.get_window_app(now);
        const all = global.display.get_tab_list(Meta.TabList.NORMAL, here).filter(w => !ofApp || tracker.get_window_app(w) === app)
            .sort((a, b) => a.get_stable_sequence() - b.get_stable_sequence());
        if (all.length) Main.activateWindow(all[(all.indexOf(now) + by + all.length) % all.length], this.now);
    }
    nextApp(by) {
        const tracker = Shell.WindowTracker.get_default(), here = global.workspace_manager.get_active_workspace();
        const apps = Shell.AppSystem.get_default().get_running().filter(a => a.is_on_workspace(here) && !a.get_id().startsWith('window:')).sort((a, b) => a.get_id() < b.get_id() ? -1 : 1);
        const now = global.display.focus_window && tracker.get_window_app(global.display.focus_window);
        const to = apps[(apps.indexOf(now) + by + apps.length) % apps.length]?.get_windows().find(w => w.get_workspace() === here);
        if (to) Main.activateWindow(to, this.now);
    }
    language(by) {
        const manager = getInputSourceManager(), all = Object.values(manager.inputSources);
        if (all.length > 1) all[(all.indexOf(manager.currentSource) + by + all.length) % all.length].activate(true);
    }
    scaleText(by) {
        const s = this.settings(LOOK), now = s.get_double('text-scaling-factor');
        s.set_double('text-scaling-factor', Math.min(3, Math.max(0.5, Math.round((now + by) * 20) / 20)));
    }
    magnify(by) {
        const s = this.settings('org.gnome.desktop.a11y.magnifier');
        s.set_double('mag-factor', Math.min(20, Math.max(1, s.get_double('mag-factor') * by)));
    }
    volume(how) { this.#volume(how); }
    brightness(by) { this.#slide('brightness', by); }
}

/** '<Super><Shift>Left' as keys. */
function parse(accelerator) {
    const MODS = {super: Clutter.KEY_Super_L, shift: Clutter.KEY_Shift_L, control: Clutter.KEY_Control_L, ctrl: Clutter.KEY_Control_L, primary: Clutter.KEY_Control_L, alt: Clutter.KEY_Alt_L};
    const mods = [...accelerator.matchAll(/<([^>]+)>/g)].map(m => MODS[m[1].toLowerCase()]);
    const keyval = Clutter[`KEY_${accelerator.replace(/<[^>]+>/g, '')}`];
    return [keyval !== undefined && mods.every(m => m !== undefined), keyval, 0, mods];
}

const {MaximizeFlags} = Meta;
const system = name => () => SystemActions.getDefault()[name]();

/** (mapping, window): is about the window in use, and does nothing without one. */
const ACTIONS = {
    'close': (m, w) => w.delete(m.now),
    'minimize': (m, w) => { if (w.can_minimize()) w.minimize(); },
    'toggle-maximized': (m, w) => { if (w.is_maximized()) w.unmaximize(); else if (w.can_maximize()) w.maximize(); },
    'maximize': (m, w) => { if (w.can_maximize()) w.maximize(); },
    'unmaximize': (m, w) => w.unmaximize(),
    'maximize-vertically': (m, w) => m.maximize(w, MaximizeFlags.VERTICAL),
    'maximize-horizontally': (m, w) => m.maximize(w, MaximizeFlags.HORIZONTAL),
    'toggle-fullscreen': (m, w) => { if (w.is_fullscreen()) w.unmake_fullscreen(); else w.make_fullscreen(); },
    'tile-left': (m, w) => m.half(w, false),
    'tile-right': (m, w) => m.half(w, true),
    'move-to-center': (m, w) => m.place(w, 0.5, 0.5),
    'move-to-side-n': (m, w) => m.place(w, undefined, 0),
    'move-to-side-s': (m, w) => m.place(w, undefined, 1),
    'move-to-side-w': (m, w) => m.place(w, 0, undefined),
    'move-to-side-e': (m, w) => m.place(w, 1, undefined),
    'move-to-corner-nw': (m, w) => m.place(w, 0, 0),
    'move-to-corner-ne': (m, w) => m.place(w, 1, 0),
    'move-to-corner-sw': (m, w) => m.place(w, 0, 1),
    'move-to-corner-se': (m, w) => m.place(w, 1, 1),
    'begin-move': (m, w) => { if (w) m.shortcut(WM, 'begin-move'); },
    'begin-resize': (m, w) => { if (w) m.shortcut(WM, 'begin-resize'); },
    'raise': (m, w) => w.raise(),
    'lower': (m, w) => w.lower(),
    'raise-or-lower': (m, w) => {
        const top = global.display.sort_windows_by_stacking(w.get_workspace().list_windows().filter(o => !o.minimized && !o.skip_taskbar)).at(-1);
        if (top === w) w.lower(); else w.raise();
    },
    'toggle-above': (m, w) => { if (w.is_above()) w.unmake_above(); else w.make_above(); },
    'toggle-on-all-workspaces': (m, w) => { if (w.is_on_all_workspaces()) w.unstick(); else w.stick(); },
    'activate-window-menu': (m, w) => {
        const r = w.get_frame_rect();
        Main.wm._windowMenuManager.showWindowMenuForWindow(w, Meta.WindowMenuType.WM, {x: r.x, y: r.y, width: 0, height: 0});
    },
    'next-window': m => m.next(1),
    'previous-window': m => m.next(-1),
    'next-of-app': m => m.next(1, true),
    'previous-of-app': m => m.next(-1, true),
    'next-app': m => m.nextApp(1),
    'previous-app': m => m.nextApp(-1),
    'show-desktop': m => m.shortcut(WM, 'show-desktop'),

    'workspace-left': m => m.go(m.beside('LEFT')),
    'workspace-right': m => m.go(m.beside('RIGHT')),
    'workspace-up': m => m.go(m.beside('UP')),
    'workspace-down': m => m.go(m.beside('DOWN')),
    'workspace-last': m => m.go(m.last()),
    'move-to-workspace-left': (m, w) => m.take(w, m.beside('LEFT')),
    'move-to-workspace-right': (m, w) => m.take(w, m.beside('RIGHT')),
    'move-to-workspace-up': (m, w) => m.take(w, m.beside('UP')),
    'move-to-workspace-down': (m, w) => m.take(w, m.beside('DOWN')),
    'move-to-workspace-last': (m, w) => m.take(w, m.last()),

    'move-to-monitor-left': (m, w) => m.toMonitor(w, 'LEFT'),
    'move-to-monitor-right': (m, w) => m.toMonitor(w, 'RIGHT'),
    'move-to-monitor-up': (m, w) => m.toMonitor(w, 'UP'),
    'move-to-monitor-down': (m, w) => m.toMonitor(w, 'DOWN'),
    'switch-monitor': m => m.shortcut(MUTTER, 'switch-monitor'),
    'brightness-up': m => m.brightness(0.05),
    'brightness-down': m => m.brightness(-0.05),

    'overview': () => Main.overview.toggle(),
    'applications': () => { if (Main.overview.visible) Main.overview.hide(); else Main.overview.showApps(); },
    'notifications': () => Main.panel.toggleCalendar(),
    'quick-settings': () => Main.panel.toggleQuickSettings(),
    'focus-notification': m => m.shortcut(SHELL, 'focus-active-notification'),
    'run-dialog': () => Main.openRunDialog(),
    'do-not-disturb': m => m.flip('org.gnome.desktop.notifications', 'show-banners'),
    'next-layout': m => m.language(1),
    'previous-layout': m => m.language(-1),

    'volume-up': m => m.volume(v => v + 0.06),
    'volume-down': m => m.volume(v => v - 0.06),
    'volume-mute': () => { const s = getMixerControl().get_default_sink(); s?.change_is_muted(!s.is_muted); },
    'mic-mute': () => { const s = getMixerControl().get_default_source(); s?.change_is_muted(!s.is_muted); },

    'screenshot-ui': () => Screenshot.showScreenshotUI(),
    'screen-recording': () => Screenshot.showScreenRecordingUI(),
    'screenshot': m => m.shortcut(SHELL, 'screenshot'),
    'screenshot-window': m => m.shortcut(SHELL, 'screenshot-window'),

    'lock': system('activateLockScreen'),
    'suspend': system('activateSuspend'),
    'logout': system('activateLogout'),
    'restart': system('activateRestart'),
    'power-off': system('activatePowerOff'),

    'screen-reader': m => m.flip(A11Y, 'screen-reader-enabled'),
    'screen-keyboard': m => m.flip(A11Y, 'screen-keyboard-enabled'),
    'text-larger': m => m.scaleText(0.05),
    'text-smaller': m => m.scaleText(-0.05),
    'high-contrast': m => m.flip('org.gnome.desktop.a11y.interface', 'high-contrast'),
    'magnifier': m => m.flip(A11Y, 'screen-magnifier-enabled'),
    'magnifier-in': m => m.magnify(1.25),
    'magnifier-out': m => m.magnify(0.8),
    'dark-style': m => { const s = m.settings(LOOK); s.set_string('color-scheme', s.get_string('color-scheme') === 'prefer-dark' ? 'default' : 'prefer-dark'); },
    'night-light': m => m.flip('org.gnome.settings-daemon.plugins.color', 'night-light-enabled'),

    'open-files': m => m.openFor(Gio.AppInfo.get_default_for_type('inode/directory', false), 'org.gnome.Nautilus.desktop'),
    'open-browser': m => m.openFor(Gio.AppInfo.get_default_for_uri_scheme('https')),
    'open-mail': m => m.openFor(Gio.AppInfo.get_default_for_uri_scheme('mailto')),
    'open-music': m => m.openFor(Gio.AppInfo.get_default_for_type('audio/x-vorbis+ogg', false)),
    'open-terminal': m => m.openFor(null, 'org.gnome.Ptyxis.desktop', 'org.gnome.Console.desktop', 'org.gnome.Terminal.desktop'),
    'open-calculator': m => m.openFor(null, 'org.gnome.Calculator.desktop'),
    'open-settings': m => m.openFor(null, 'org.gnome.Settings.desktop'),
    'open-help': m => m.openFor(null, 'yelp.desktop'),
};
