AstroStack: a small Siril-inspired Android app (independent code, not a Siril port).
Build: open this folder in Android Studio, let it sync, press Run. GitHub Actions also builds the APK on push.
Order: Darks, Flats (bias-subtracted if needed) > Stack lights > Background > Remove stars (optional) > Denoise > Stretch > Save.
The slider sets the autostretch brightness. Inputs: FITS, DNG, PEF, PNG, JPEG. build-apk.sh builds without Gradle.
Version 1.5: star removal and star mask, denoise with five wavelet levels and 1x/2x/3x strength, arcsinh stretch option, 16 bit TIFF export, undo/redo history (3 steps), Messier names (M1 to M110) work offline.
License: GPL-3.0-or-later (see LICENSE.md). Stacking, autostretch, SCNR and background rules follow Siril, (c) its authors.
