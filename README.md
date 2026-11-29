# My Tasks — Android app (no server)

The app shows your task list. When you send a natural-language command, it asks **Termux** to run `claude -p` once (using your Claude subscription), reads the answer, and applies the edits. Nothing runs in the background between commands.

- Tasks are stored in the app. Manual editing works offline.
- Offline commands wait in a queue and run once Claude is reachable again.
- 🎤 listens continuously (long pauses are fine) until you tap it again. The text lands in the box so you can fix it before sending; nothing is sent automatically. It uses Android's speech recognizer and prefers offline mode (install the FR/EN offline packs).
- ⇩ / ⇧ export and import a JSON backup.

## 1. Termux (once)

Use Termux from **F-Droid or GitHub**, not Google Play.

```bash
pkg update && pkg upgrade -y
pkg install nodejs
npm install -g @anthropic-ai/claude-code
claude                      # sign in with your subscription, then /exit

# Let other apps (My Tasks) run commands in Termux:
mkdir -p ~/.termux
echo "allow-external-apps=true" >> ~/.termux/termux.properties
termux-reload-settings
```

Check that it works from Termux: `echo 'say hi' | claude -p --model haiku`

## 2. Build the APK

**Option A — GitHub (nothing to install):**
1. Create a private GitHub repo and push this folder.
2. Actions → **Build APK** runs on its own (or click *Run workflow*).
3. Open the finished run → download **my-tasks-apk** → unzip → `app-debug.apk`.

**Option B — Android Studio:** open the folder, let it sync, then *Build → Build APK(s)*.

## 3. Install on the phone

1. Open `app-debug.apk` and allow installing from that source.
2. Launch **My Tasks** and accept **"Run commands in Termux environment"**.
   If you missed the prompt, tap the status at the top (“Tap to allow Termux”), or go to Settings → Apps → My Tasks → Permissions → Additional permissions.
3. Recommended: Settings → Apps → Termux → Battery → **Unrestricted**, so Android doesn't block Termux from starting in the background.

## Troubleshooting

| What you see | Fix |
|---|---|
| `Allow external apps is disabled` | Step 1: `allow-external-apps=true`, then `termux-reload-settings` |
| `claude not found in Termux` | `npm install -g @anthropic-ai/claude-code` in Termux |
| Commands stay queued while online | Run `echo hi \| claude -p` in Termux: the login has probably expired, so run `claude` again |
| `No Termux` | Termux isn't installed (or it's the Play Store build) |

The model is `haiku` (the `MODEL` constant in `app/src/main/assets/index.html`). Change it to `sonnet` if commands get misunderstood.
