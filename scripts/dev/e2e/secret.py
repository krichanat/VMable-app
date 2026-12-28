"""Puts a text on the clipboard that is marked as a password. For tests/Both.kt."""
import gi

gi.require_version("Gtk", "4.0")
from gi.repository import Gdk, GLib, Gtk


def show(app):
    window = Gtk.ApplicationWindow(application=app, title="Secret", default_width=300, default_height=200)
    window.present()

    def copy():
        window.get_clipboard().set_content(Gdk.ContentProvider.new_union([
            Gdk.ContentProvider.new_for_bytes("text/plain;charset=utf-8", GLib.Bytes.new(b"keeper's password")),
            Gdk.ContentProvider.new_for_bytes("x-kde-passwordManagerHint", GLib.Bytes.new(b"secret"))]))
    GLib.timeout_add(1500, copy)


app = Gtk.Application(application_id="com.vmable.Secret")
app.connect("activate", show)
app.run()
