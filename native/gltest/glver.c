/* Which OpenGL (ES) versions and extensions come out of the driver?   SPDX-License-Identifier: GPL-2.0-or-later */
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <stdio.h>
#include <stdlib.h>
int main(void){ setvbuf(stdout,0,_IONBF,0); EGLDisplay d=eglGetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA,0,0); eglInitialize(d,0,0); eglBindAPI(EGL_OPENGL_ES_API);
 int v[][2]={{3,2},{3,1},{3,0},{2,0}}; for(int i=0;i<4;i++){ EGLContext c=eglCreateContext(d,0,0,(EGLint[]){EGL_CONTEXT_MAJOR_VERSION,v[i][0],EGL_CONTEXT_MINOR_VERSION,v[i][1],EGL_NONE}); printf("ES %d.%d: %s 0x%x\n",v[i][0],v[i][1],c?"yes":"no",eglGetError());
 if(c){ eglMakeCurrent(d,0,0,c); printf("%s | %s\n%s\n",glGetString(GL_RENDERER),glGetString(GL_VERSION),glGetString(GL_EXTENSIONS)); break; } }
 eglBindAPI(EGL_OPENGL_API); EGLContext c=eglCreateContext(d,0,0,0); if(c){eglMakeCurrent(d,0,0,c); printf("desktop GL %s\n",glGetString(GL_VERSION)); const char*(*gs)(int,int)=(void*)eglGetProcAddress("glGetStringi"); int n=0; glGetIntegerv(0x821D,&n); for(int i=0;i<n;i++)puts(gs(GL_EXTENSIONS,i));} return 0; }
