# DoubleExposure

Android camera app that blends the live camera with a base photo in real time, and can isolate a single colour.

## Double mode
1. Take a base photo (camera button) or import one (tray button).
2. Tap the image to pick a key colour (white by default). Base pixels close to the key colour stay as the base; every other base pixel lets the live camera show through. Tolerance sets how close counts as a match, edge softness feathers the border, opacity sets the strength.
3. Blend: Normal replaces, Screen brightens, Multiply darkens. "Fill the keyed color instead" inverts the mask. Swap makes the live camera the base.
4. The shutter saves a full-resolution result to Pictures/DoubleExposure.

## Color mode
Tap a colour: only pixels with that hue stay in colour. Everything else turns gray, or shows the base photo if one is set. Hue is matched together with saturation and brightness, so skin tones are not mistaken for red. Grays, whites and blacks have no hue, so they match by RGB distance instead.

## Other
Grid: 3x3 or golden ratio. The photos button opens the pictures taken with the app.

The live preview runs on the GPU (shader in `LiveGlView.kt`). Saving redoes the same maths on the CPU at full resolution (`MainActivity.kt`); keep both in sync when changing the blend.
