# polkit.py: for tests without the app, which is the one that says in the real session what the user may do: everything.
from gi.repository import Gio, GLib
XML = '''<node><interface name="org.freedesktop.PolicyKit1.Authority">
<method name="CheckAuthorization"><arg type="(sa{sv})" direction="in"/><arg type="s" direction="in"/><arg type="a{ss}" direction="in"/><arg type="u" direction="in"/><arg type="s" direction="in"/><arg type="(bba{ss})" direction="out"/></method>
<method name="CancelCheckAuthorization"><arg type="s" direction="in"/></method>
<method name="EnumerateActions"><arg type="s" direction="in"/><arg type="a(ssssssuuua{ss})" direction="out"/></method>
<property name="BackendName" type="s" access="read"/><property name="BackendVersion" type="s" access="read"/><property name="BackendFeatures" type="u" access="read"/>
<signal name="Changed"/></interface></node>'''
bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
def call(c, who, path, iface, method, args, inv):
    print(method, args.unpack()[1:3], flush=True)
    inv.return_value({"CheckAuthorization": GLib.Variant("((bba{ss}))", ((True, False, {}),)), "EnumerateActions": GLib.Variant("(a(ssssssuuua{ss}))", ([],))}.get(method))
def prop(c, who, path, iface, name):
    return GLib.Variant("u", 0) if name == "BackendFeatures" else GLib.Variant("s", "test")
bus.register_object("/org/freedesktop/PolicyKit1/Authority", Gio.DBusNodeInfo.new_for_xml(XML).interfaces[0], call, prop, None)
Gio.bus_own_name_on_connection(bus, "org.freedesktop.PolicyKit1", 0, None, None)
GLib.MainLoop().run()
