# Bubble Translate

Live screen translator for manga, manhwa and manhua on Android (built for the Galaxy S24 Ultra, Android 11+).
It reads text on your screen and paints clean translations over the speech bubbles. Translations follow the page as you scroll.

## Get the APK (no PC tools needed)

1. Create a free account at github.com and make a **new repository** (Private is fine).
2. Click **"uploading an existing file"** and drag in **everything inside this folder**.
   Hidden folders like `.github` can be skipped on upload. If so, add the build script by hand (step 3).
3. Click **Add file → Create new file**, name it `.github/workflows/build.yml`, paste in the contents of
   `.github/workflows/build.yml` from this folder, then click **Commit**.
4. Open the **Actions** tab. The "Build APK" run takes about 5 minutes.
5. When it turns green, open **Releases** on the repo's main page and download `BubbleTranslate.apk` on your phone.
6. Install it. Android will ask you to allow installs from your browser or Files app. Allow it.

(Android Studio works too: open this folder and click Run.)

## First run on the S24 Ultra

1. Open Bubble Translate and tap **Grant** next to *Display over other apps*.
2. Recommended: turn on **Crisp overlay** (Settings → Accessibility → Installed apps → Bubble Translate overlay).
   If it's greyed out, go to Settings → Apps → Bubble Translate → ⋮ (top right) → **Allow restricted settings**, then try again.
   Without it, Android keeps the boxes about 80% opaque so your swipes still reach the reader app.
3. Pick your **From** language (Auto-detect works) and your **To** language, then tap **Start translator**.
   When Android asks what to share, pick **Entire screen**.
4. Open your reader. Tap the floating **文A** bubble to pause or resume. Long-press it to open settings.
   You can also add the **Translate screen** tile to Quick Settings.

## Engines

| Engine | Speed | Quality | Needs |
|---|---|---|---|
| Google | fast | good | internet |
| Offline (ML Kit) | fastest | basic | ~30 MB model download per language, once |
| AI (Gemini / OpenAI / Claude / any OpenAI-compatible URL) | ~0.5–2 s | best, keeps names and tone consistent | your API key |
| AI Vision (Gemini) | 1–3 s per screen | best for vertical or stylised text | Gemini key |

You can get a free Gemini key at https://aistudio.google.com/apikey. You can change model names in the app if a default model is retired.

## How it stays fast while you scroll

* The screen is captured at ~1080p. Each frame is turned into a tiny brightness fingerprint, which takes a few milliseconds.
* Comparing fingerprints shows exactly how far the page scrolled, so translations already on screen move with it and aren't re-read.
* New bubbles are OCR'd on the phone with ML Kit. Bubbles already translated are skipped, and results are cached, so scrolling back up is instant.
* A new page or a different app is detected and the overlay clears right away.
