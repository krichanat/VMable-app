/* Between finger-fixes.c and finger-mouse.c, both in libvmable-kms.so */
#pragma once
struct wl_client;
struct wl_display;

enum touch_is { NO_TOUCH, TOUCH_BEGINS, TOUCH_MOVES, TOUCH_LIFTS, TOUCH_TAKEN_BACK };

/* finger-fixes.c */
enum touch_is touch_type(const void *event);
void tapped(struct wl_client *client);          /* a tap that the program gets as a click: it may want the keyboard */

/* finger-mouse.c */
void fingers_as_mouse(struct wl_display *display);      /* from the first program with a mouse on */
