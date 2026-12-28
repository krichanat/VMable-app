/* Between finger-fixes.c, finger-mouse.c, title-drag.c and scroll-speed.c, all in libvmable-kms.so */
#pragma once
#include <stdbool.h>
struct wl_client;
struct wl_display;

enum touch_is { NO_TOUCH, TOUCH_BEGINS, TOUCH_MOVES, TOUCH_LIFTS, TOUCH_TAKEN_BACK };

/* finger-fixes.c */
enum touch_is touch_type(const void *event);
bool is_scroll(const void *event);
void tapped(struct wl_client *client);          /* a tap that the program gets as a click: it may want the keyboard */

/* finger-mouse.c */
void fingers_as_mouse(struct wl_display *display);      /* from the first program with a mouse on */

/* scroll-speed.c */
double touchpad_scroll_speed(void);             /* less than 0: natural scrolling, never 0 */
bool scrolls_short(struct wl_client *client);   /* a GTK 4 program */
extern const double SHORT;                      /* so much shorter than the others */
