/*
 * What Android and Ubuntu have in common, GNOME's side (the app's is linux/Together.kt): the clipboard, notifications both ways, and
 * files and links that Android hands over. A Wayland program sees the clipboard only while its window is in front, and no program sees
 * another one's notifications: the shell can do both.
 */
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import Meta from 'gi://Meta';
import St from 'gi://St';

import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as MessageTray from 'resource:///org/gnome/shell/ui/messageTray.js';

const INTERFACE = `<node><interface name="com.vmable.Together">
  <method name="Copy"><arg type="s" direction="in" name="text"/></method>
  <method name="CopyPicture"><arg type="ay" direction="in" name="png"/></method>
  <method name="Folder"><arg type="b" direction="in" name="there"/></method>
  <method name="Show">
    <arg type="s" direction="in" name="key"/><arg type="s" direction="in" name="app"/><arg type="s" direction="in" name="name"/>
    <arg type="s" direction="in" name="title"/><arg type="s" direction="in" name="body"/><arg type="as" direction="in" name="actions"/>
    <arg type="ay" direction="in" name="icon"/><arg type="x" direction="in" name="seconds"/>
  </method>
  <method name="Close"><arg type="s" direction="in" name="key"/></method>
  <method name="Brightness"><arg type="d" direction="in" name="value"/></method>
  <method name="SetQuiet"><arg type="b" direction="in" name="on"/></method>
  <method name="Open"><arg type="s" direction="in" name="uri"/></method>
  <method name="Press"><arg type="u" direction="in" name="id"/><arg type="i" direction="in" name="action"/></method>
  <method name="Dismiss"><arg type="u" direction="in" name="id"/></method>
</interface></node>`;
const {DISMISSED, SOURCE_CLOSED} = MessageTray.NotificationDestroyedReason;
const LONGEST = 200000;             // letters: Android's clipboard takes about 1 MB with everything
const LARGEST = 10 << 20;          // bytes of a picture
const TEXTS = ['UTF8_STRING', 'STRING', 'TEXT'];
const ANDROID = 'vmable-android';   // the folder of Android's apps in the list of apps, by the category that linux/AndroidApps.kt gives them
const SECRET = 'x-kde-passwordManagerHint';     // KeePassXC and others mark passwords with it
const [TITLE, BODY] = [200, 2000];

export class Together {
    /** [tell](method, type, args) calls the app; [allowed](call) throws if it is not the app that calls. */
    constructor(tell, allowed) {
        this._tell = tell;
        this._allowed = allowed;
        this._sources = new Map();      // Android's app: its source here
        this._shown = new Map();        // Android's key: its notification here
        this._ubuntu = new Map();       // a number: a notification of Ubuntu's own
        this._next = 1;

        this._clipboard = St.Clipboard.get_default();
        global.display.get_selection().connectObject('owner-changed', (_, type) => {
            if (type === Meta.SelectionType.SELECTION_CLIPBOARD) this._copied();
        }, this);

        for (const source of Main.messageTray.getSources()) this._listen(source);
        Main.messageTray.connectObject('source-added', (_, source) => this._listen(source),
            'source-removed', (_, source) => source.disconnectObject(this), this);

        this._banners = new Gio.Settings({schema_id: 'org.gnome.desktop.notifications'});
        this._banners.connectObject('changed::show-banners', () => this._tell('Quiet', '(b)', [!this._banners.get_boolean('show-banners')]), this);

        this._object = Gio.DBusExportedObject.wrapJSObject(INTERFACE, this);
        this._object.export(Gio.DBus.session, '/com/vmable/Together');
    }

    destroy() {
        this._object.unexport();
        this._banners.disconnectObject(this);
        global.display.get_selection().disconnectObject(this);
        Main.messageTray.disconnectObject(this);
        for (const source of Main.messageTray.getSources()) source.disconnectObject(this);
        for (const {notification} of this._ubuntu.values()) this._forget(notification);
        for (const source of [...this._sources.values()]) source.destroy(SOURCE_CLOSED);
    }

    // ---- from the app

    CopyAsync([text], call) { return this._do(call, () => { this._last = text; this._own(() => this._clipboard.set_text(St.ClipboardType.CLIPBOARD, text)); }); }
    CopyPictureAsync([png], call) { return this._do(call, () => { this._last = null; this._own(() => this._clipboard.set_content(St.ClipboardType.CLIPBOARD, 'image/png', new GLib.Bytes(png))); }); }
    /** The clipboard says at once that it has changed: this change is not to go back. */
    _own(change) { this._ours = true; try { change(); } finally { this._ours = false; } }
    CloseAsync([key], call) { return this._do(call, () => this._shown.get(key)?.destroy(SOURCE_CLOSED)); }
    PressAsync([id, action], call) {
        return this._do(call, () => {
            const n = this._ubuntu.get(id)?.notification;
            if (action < 0) n?.activate(); else n?.actions[action]?.activate();
        });
    }
    DismissAsync([id], call) { return this._do(call, () => this._ubuntu.get(id)?.notification.destroy(DISMISSED)); }
    SetQuietAsync([on], call) { return this._do(call, () => this._banners.set_boolean('show-banners', !on)); }
    /** Android's slider has moved: GNOME's goes along, without the bar that it shows for its own. */
    BrightnessAsync([value], call) {
        return this._do(call, () => {
            const manager = Main.brightnessManager;
            if (!manager.globalScale) return;
            manager._showOSD = () => {};
            try { manager.globalScale.value = value; } finally { delete manager._showOSD; }
        });
    }
    OpenAsync([uri], call) {
        return this._do(call, () => {
            const scheme = GLib.uri_parse_scheme(uri);
            if (!['http', 'https', 'file'].includes(scheme)) throw new Error(`not opened: ${scheme}`);
            Main.overview.hide();
            return new Promise((done, fail) => Gio.AppInfo.launch_default_for_uri_async(uri, global.create_app_launch_context(0, -1), null, (_, result) => {
                try { done(Gio.AppInfo.launch_default_for_uri_finish(result)); } catch (e) { fail(e); }
            }));
        });
    }

    FolderAsync([there], call) {
        return this._do(call, () => {
            const all = new Gio.Settings({schema_id: 'org.gnome.desktop.app-folders'});
            const names = all.get_strv('folder-children');
            if (names.includes(ANDROID) === there) return;
            const one = new Gio.Settings({schema_id: 'org.gnome.desktop.app-folders.folder', path: `${all.path}folders/${ANDROID}/`});
            if (there) { one.set_string('name', 'Android'); one.set_strv('categories', ['X-VMable-Android']); }
            else for (const key of one.settings_schema.list_keys()) one.reset(key);
            all.set_strv('folder-children', there ? [...names, ANDROID] : names.filter(n => n !== ANDROID));
        });
    }

    /** A notification of Android's. It is only put into the list: Android shows its own banner, also over this desktop. */
    ShowAsync([key, app, name, title, body, actions, icon, seconds], call) {
        return this._do(call, () => {
            const looks = {title: title || name, body, datetime: GLib.DateTime.new_from_unix_local(seconds)};
            let n = this._shown.get(key);
            if (n) n.set(looks);
            else {
                let source = this._sources.get(app);
                if (!source) {
                    source = new MessageTray.Source({title: name, icon: icon.length ? new Gio.BytesIcon({bytes: new GLib.Bytes(icon)}) : new Gio.ThemedIcon({name: 'phone-symbolic'})});
                    this._sources.set(app, source);
                    source.connect('destroy', () => this._sources.delete(app));
                    Main.messageTray.add(source);
                }
                n = new MessageTray.Notification({source, ...looks, urgency: MessageTray.Urgency.LOW, resident: true});
                this._shown.set(key, n);
                n.connect('activated', () => this._tell('Clicked', '(si)', [key, -1]));
                n.connect('destroy', (_, reason) => {
                    this._shown.delete(key);
                    if (reason === DISMISSED) this._tell('Closed', '(s)', [key]);
                });
                source.addNotification(n);
            }
            n.clearActions();
            actions.forEach((label, i) => n.addAction(label, () => this._tell('Clicked', '(si)', [key, i])));
        });
    }

    async _do(call, what) {
        try {
            await this._allowed(call);
            await what();
            call.return_value(null);
        } catch (e) {
            call.return_error_literal(Gio.DBusError, Gio.DBusError.FAILED, e.message);
        }
    }

    // ---- to the app

    /** Now, and whenever the app has come back: it sends what Android has. */
    again() { this._tell('Ready', '()', []); }

    _copied() {
        if (this._ours) return;
        const types = this._clipboard.get_mimetypes(St.ClipboardType.CLIPBOARD);
        if (types.includes(SECRET)) return;
        // Cells of a table come as text and as a picture: then the text is meant.
        if (types.includes('image/png') && !types.some(t => t.startsWith('text/plain') || TEXTS.includes(t))) {
            this._clipboard.get_content(St.ClipboardType.CLIPBOARD, 'image/png', (_, bytes) => {
                if (!bytes?.get_size() || bytes.get_size() > LARGEST) return;
                this._last = null;
                this._tell('CopiedPicture', '(ay)', [bytes.toArray()]);
            });
            return;
        }
        this._clipboard.get_text(St.ClipboardType.CLIPBOARD, (_, text) => {
            if (!text || text === this._last || text.length > LONGEST) return;
            this._last = text;
            this._tell('Copied', '(s)', [text]);
        });
    }

    _listen(source) {
        // "... is ready" is about a window, and is of no use where there are none.
        if ([...this._sources.values()].includes(source) || source.constructor.name === 'WindowAttentionSource') return;
        source.connectObject('notification-added', (_, n) => this._noticed(source, n), this);
    }

    _noticed(source, n) {
        if (n.isTransient || n.forFeedback || n.urgency === MessageTray.Urgency.LOW) return;
        if (!source.policy.showBanners && n.urgency !== MessageTray.Urgency.CRITICAL) return;        // Do Not Disturb, or this program is not to disturb
        const id = this._next++;
        const one = {notification: n, idle: 0};
        this._ubuntu.set(id, one);
        const say = () => {
            one.idle = 0;
            const body = n.useBodyMarkup ? plain(n.body) : n.body;
            this._tell('Noticed', '(usssas)', [id, source.title || 'Ubuntu', (n.title ?? '').slice(0, TITLE), (body ?? '').slice(0, BODY), n.actions.slice(0, 3).map(a => a.label)]);
            return GLib.SOURCE_REMOVE;
        };
        const later = () => { one.idle ||= GLib.idle_add(GLib.PRIORITY_DEFAULT_IDLE, say); };    // its buttons come after it
        later();
        n.connectObject('notify::title', later, 'notify::body', later, 'destroy', () => {
            this._forget(n, one);
            this._ubuntu.delete(id);
            this._tell('Gone', '(u)', [id]);
        }, this);
        one.forget = () => { if (one.idle) GLib.source_remove(one.idle); one.idle = 0; };
    }

    _forget(n, one = [...this._ubuntu.values()].find(o => o.notification === n)) {
        one?.forget();
        n.disconnectObject(this);
    }
}

/** Without the few tags that a notification may have. */
function plain(text) {
    return (text ?? '').replace(/<[^>]*>/g, '').replace(/&(lt|gt|quot|apos|amp);/g, (_, w) => ({lt: '<', gt: '>', quot: '"', apos: "'", amp: '&'}[w]));
}
