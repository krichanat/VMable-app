// VMable clipboard for GNOME Shell (Wayland and X11).
//
// On GNOME Wayland only the focused window gets clipboard contents, so an ordinary background agent
// cannot see copies. The shell itself can, so the agent lives here as an extension.
//
// Same line protocol as the Windows agent (vmable-agent.ps1): "T <base64 UTF-8 text>\n" in both
// directions over TCP to 10.0.2.100:7777, a QEMU guestfwd that ends in the VMable app.
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import Meta from 'gi://Meta';
import St from 'gi://St';
import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';

const HOST = '10.0.2.100';
const PORT = 7777;
const RETRY_SECONDS = 3;

export default class VmableClipboard extends Extension {
    enable() {
        this._clipboard = St.Clipboard.get_default();
        this._last = null;          // last text seen on either side: stops echoes
        this._queue = [];           // lines waiting to be written (one write in flight at a time)
        this._writing = false;
        this._selection = global.display.get_selection();
        this._ownerId = this._selection.connect('owner-changed', (_sel, type) => {
            if (type === Meta.SelectionType.SELECTION_CLIPBOARD)
                this._sendLocalClipboard();
        });
        this._connect();
    }

    disable() {
        this._selection?.disconnect(this._ownerId);
        this._selection = null;
        if (this._retryId) {
            GLib.source_remove(this._retryId);
            this._retryId = 0;
        }
        this._drop();
        this._clipboard = null;
    }

    _connect() {
        this._cancel = new Gio.Cancellable();
        const client = new Gio.SocketClient({timeout: 10});
        client.connect_to_host_async(`${HOST}:${PORT}`, PORT, this._cancel, (c, res) => {
            try {
                this._conn = c.connect_to_host_finish(res);
            } catch (e) {
                this._retry();
                return;
            }
            this._out = this._conn.get_output_stream();
            this._in = new Gio.DataInputStream({base_stream: this._conn.get_input_stream()});
            // Like the Windows agent: what is on the clipboard now is not news to the other side.
            this._clipboard.get_text(St.ClipboardType.CLIPBOARD, (_c, text) => {
                if (text !== null)
                    this._last = text;
            });
            this._readLine();
        });
    }

    _retry() {
        this._drop();
        if (!this._clipboard || this._retryId)
            return;
        this._retryId = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, RETRY_SECONDS, () => {
            this._retryId = 0;
            this._connect();
            return GLib.SOURCE_REMOVE;
        });
    }

    _drop() {
        this._cancel?.cancel();
        try {
            this._conn?.close(null);
        } catch (e) {}
        this._conn = this._in = this._out = this._cancel = null;
        this._queue = [];
        this._writing = false;
    }

    // Android -> guest
    _readLine() {
        const input = this._in;
        input.read_line_async(GLib.PRIORITY_DEFAULT, this._cancel, (s, res) => {
            let line;
            try {
                [line] = s.read_line_finish_utf8(res);
            } catch (e) {
                if (input === this._in)
                    this._retry();
                return;
            }
            if (line === null) {        // the app closed the channel
                this._retry();
                return;
            }
            if (line.startsWith('T ')) {
                const text = new TextDecoder().decode(GLib.base64_decode(line.slice(2).trim()));
                this._last = text;
                this._clipboard.set_text(St.ClipboardType.CLIPBOARD, text);
            }
            this._readLine();
        });
    }

    // guest -> Android
    _sendLocalClipboard() {
        this._clipboard.get_text(St.ClipboardType.CLIPBOARD, (_c, text) => {
            if (text === null || text === this._last)
                return;
            this._last = text;
            const b64 = GLib.base64_encode(new TextEncoder().encode(text));
            this._write(new TextEncoder().encode(`T ${b64}\n`));
        });
    }

    _write(bytes) {
        if (!this._out)
            return;
        this._queue.push(bytes);
        this._pump();
    }

    _pump() {
        if (this._writing || this._queue.length === 0 || !this._out)
            return;
        this._writing = true;
        const out = this._out;
        out.write_all_async(this._queue.shift(), GLib.PRIORITY_DEFAULT, this._cancel, (s, res) => {
            try {
                s.write_all_finish(res);
            } catch (e) {
                if (out === this._out)
                    this._retry();
                return;
            }
            this._writing = false;
            this._pump();
        });
    }
}
