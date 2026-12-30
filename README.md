AstroStack: a small Siril-inspired Android app (independent code, not a Siril port).
Build: open this folder in Android Studio, let it sync, press Run. GitHub Actions also builds the APK on push.
Order: Darks, Flats (bias-subtracted if needed) > Stack lights > Background > Remove stars (optional) > Denoise > Save.
The slider sets the stretch strength. Stretch is non-destructive and can be a chain of steps: Mode MTF/asinh chooses the curve of the next step, Stretch + adds a step with the slider strength (long-press adds an inverse step, which brings the background back down), Stretch - removes the last step, and moving the slider edits the last step's strength. The status line lists the chain, for example "stretch mtf 30 asinh 20 inv asinh 20". FITS, TIFF and PNG exports apply the whole chain; with no steps they stay linear. Remove stars saves the original star pixels, Restore stars blends them back. Inputs: FITS, DNG, PEF, PNG, JPEG. build-apk.sh builds without Gradle.
Version 1.9: fixed the star removal background interpolation types; the CI generates and commits one debug keystore, so every APK has the same signature and updates install without uninstalling.
Version 1.8: star removal uses a local sky threshold and an interpolated ring background, so bright nebulosity is preserved instead of being flattened.
Version 1.7: chainable non-destructive stretch with MTF and arcsinh inverse steps; the CI keeps one debug keystore so APK updates install over each other.
Version 1.6: non-destructive repeatable stretch, star removal crash fix near image borders, Restore stars button, exports follow the preview stretch.
Version 1.5: star removal and star mask, denoise with five wavelet levels and 1x/2x/3x strength, arcsinh stretch option, 16 bit TIFF export, undo/redo history (3 steps), Messier names (M1 to M110) work offline.
License: GPL-3.0-or-later (see LICENSE.md). Stacking, autostretch, SCNR and background rules follow Siril, (c) its authors.
