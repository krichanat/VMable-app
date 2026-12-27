/*
 * Extensions that the app's "Customize" page has put into the user's folder (usr/local/bin/vmable-look). GNOME looks there only when
 * it starts. This shows it a new one at once, in the way its own installer does (ui/extensionDownloader.js).
 */
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';

import {ExtensionType} from 'resource:///org/gnome/shell/misc/extensionUtils.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';

const INTERFACE = `<node><interface name="com.vmable.Extensions">
  <method name="Load"><arg type="s" direction="in" name="uuid"/></method>
</interface></node>`;

export class Looks {
    constructor() {
        this._object = Gio.DBusExportedObject.wrapJSObject(INTERFACE, this);
        this._object.export(Gio.DBus.session, '/com/vmable/Extensions');
    }

    destroy() { this._object.unexport(); }

    async LoadAsync([uuid], call) {
        try {
            const all = Main.extensionManager;
            const dir = Gio.File.new_for_path(GLib.build_filenamev([global.userdatadir, 'extensions', uuid]));
            if (!/^[\w.@+-]+$/.test(uuid) || !dir.query_exists(null)) throw new Error(`${uuid} is not here`);
            if (!all.lookup(uuid)) await all.loadExtension(all.createExtensionObject(uuid, dir, ExtensionType.PER_USER));
            call.return_value(null);
        } catch (e) {
            call.return_error_literal(Gio.DBusError, Gio.DBusError.FAILED, e.message);
        }
    }
}
