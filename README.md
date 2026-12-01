# Artifact Hub (Android)

One app for your claude.ai artifact pages. Each page opens in its own window
that stays alive in the background, so going back to it shows the same page,
no new tab, no reload.

- **Add a page:** paste its link in the box (or tap *Paste*), or share a
  claude.ai link to **Artifact Hub** from Chrome or the Claude app.
- **Open with:** claude.ai artifact links can open straight in the app
  (Android settings → Apps → Artifact Hub → Open by default → add the link).
- **⋯ on a page:** rename, colour, *Add to home screen* (its own icon that
  opens that page directly), reload, close, move up/down, remove (with Undo).
- **Mic:** pages that use the microphone (like My Tasks dictation) ask for
  it once.
- Back goes back inside the page, then to the list. Up to 6 pages stay loaded;
  the least recently used one is freed first.

## Sign in

The first page asks you to sign in to claude.ai. Google sign-in is blocked by
Google inside apps like this one, so use **Continue with email**. The session is
kept between launches.

## Build

Push to GitHub: Actions → **Build APK** builds it, and pushes to `main` publish
it as the **latest** release (`my-tasks.apk`). Or open the folder in Android
Studio → *Build → Build APK(s)*.

The previous offline task app (Termux + local storage) is on the
`continuous-voice-artifact-look` branch.
