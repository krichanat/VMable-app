# Skills for Claude

These files teach Claude to set VMable up together with you. You need [Claude Code](https://code.claude.com/docs) on a computer, in the terminal or in the desktop app, and a USB cable.

**The easy way:** drag [`claude_auto_install.md`](../claude_auto_install.md) into Claude Code and press Enter. It checks your device, tells you when to plug the cable in and what to tap, installs VMable, starts Ubuntu, and suggests what to add.

**ภาษาไทย:** ลากไฟล์ [`claude_auto_install.md`](../claude_auto_install.md) ใส่ Claude Code แล้วกด Enter ได้เลย มันจะเช็คเครื่อง บอกว่าต้องเสียบสายตอนไหนและกดอะไร ติดตั้ง เปิด Ubuntu ให้ แล้วแนะนำแอป extension และธีมที่ลงต่อได้

| File | What for |
|---|---|
| [`claude_auto_install.md`](../claude_auto_install.md) | From nothing to a running Ubuntu |
| [`claude_apps_skill.md`](claude_apps_skill.md) | Chrome, WPS Office, OBS, VS Code and other programs |
| [`claude_customize_skill.md`](claude_customize_skill.md) | Pointers, icons, GNOME extensions and Ubuntu's language |
| [`claude_smooth-zoom_skill.md`](claude_smooth-zoom_skill.md) | Smooth zoom, and calibrating the lenses |
| [`claude_camera-ai_skill.md`](claude_camera-ai_skill.md) | Sharper zoom photos, NPU |
| [`claude_update_skill.md`](claude_update_skill.md) | A newer VMable, keeping Ubuntu |
| [`claude_troubleshoot_skill.md`](claude_troubleshoot_skill.md) | When something does not work |

Each file works by itself. To keep one as a skill that Claude finds without being given the file, save it as `SKILL.md` in a folder of its own:

```bash
mkdir -p ~/.claude/skills/vmable-smooth-zoom
cp skills/claude_smooth-zoom_skill.md ~/.claude/skills/vmable-smooth-zoom/SKILL.md
```

Claude asks before it changes a setting of Android. You tap permissions, PINs and terms yourself. The files are plain text, so you can read what Claude is told before you use them.

If you change a label in the app, run `scripts/check-public.py`. It compares the labels in these files with the app's own.
