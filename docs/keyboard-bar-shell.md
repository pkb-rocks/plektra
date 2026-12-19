# Keyboard bar styles

The keyboard bar has two styles, switched live on the same view tree:

- **Arc**: the established chrome (`ImeChromeLayout` with `KeyboardBarGeometry`, `KeyboardBarRowGeometry` and the `LedStatusView` strip). The modifier indicators are arcs in the display corners.
- **Contour**: the contour bar (`inputmethod/bar/ContourShell`), a runtime mode of the same `ImeChromeLayout`. Light guides run around the outer keys.

Arc is the default. Both styles stay: neither replaces the other.

## Switching

The choice is **Settings › Keyboard bar › Keyboard bar style** (setting link `status_bar.contour_bar`). It is offered only while rounded display corners are on, because both styles differ only there. The preference is `keyboard_bar_shell` (`arc` or `contour`) and is part of the backup.

**Light guide spacing** (setting link `status_bar.contour_spacing`, preference `contour_light_guide_spacing`, backed up) sets the guide's distance from the display edge and from the keys: compact (3.5 dp each, default) or roomy (5 dp each).

**Lift the contour above the navigation bar** (setting link `status_bar.contour_plain_with_navigation_bar`, preference `contour_plain_with_navigation_bar`, backed up) keeps the contour bar and its curvature when Android reserves room for a navigation bar below the keyboard, and moves the bar up onto that room.

A change applies to the open keyboard at once:

1. The service reacts to the preference.
2. It calls `CandidatesBarController.refreshContourShell()`.
3. That re-runs `StatusBarController.applyContourShell()` for both controller instances.

No view is recreated, so focus, the input connection and open surfaces stay as they are.

## Engagement

`applyContourShell()` picks the contour mode from the chrome's state:

- `BAR`: a bar row ends the chrome.
- `KEYS_ONLY`: the software keyboard.
- `CORNERS`: SYM, emoji and clipboard pages.
- `LEDS_ONLY`: the LED-only strip.

The established chrome stays on the same view tree where the contour does not apply, which today means the software keyboard's overlay pages and rounded corners being off.

| Situation | Contour geometry and look |
|---|---|
| Hardware bar, suggestions above the variation row | yes |
| Actions-first arrangement (suggestions last) | yes, on the suggestions row |
| Slim shared row | yes, on the last bar row; which rows show stays the Slim decision |
| Calibration preview | yes, the contour follows the preview |
| Rounded corners off | no, established chrome; the switch is not offered |
| Candidates view instance | when its last row is a bar row |
| Open SYM page, emoji and clipboard surfaces | all guides in the corners, the lowest keys yield inside the corners only, a loose corner icon moves inside its cell; no extra height, no cut keys |
| Software keyboard | outer keys of the bottom row concentric with the corners, no light guides, no added height; overlay pages keep the established chrome |
| LED-only strip | guides in the rounded corners, the straight edge stays free; the strip alone keeps the input region |

## How the contour bar works

Each phase has one rule, and no phase feeds back into an earlier one.

1. **Measure** (`beforeMeasure`). The bottom row's inset below its keys follows from the calibrated display edge plus the light guide clearance. It is applied through the hook of whichever bar row ends the chrome (`VariationBarView.setContourBottomInset`, `FullSuggestionsBar.setContourBottomInset`); keys keep their height and the row grows. Only the lowest keys of that row meet the corners. In LED-only, the height is what the laid-out guides need, groove, round caps and full glow (`LightGuidePainter.reach`) included.
2. **Layout** (`afterLayout`). The contour model is built from the outer keys' laid-out bounds. This step only computes, it never measures. On SYM, emoji and clipboard pages the guides stay on the display corners and the corner's content yields: keys of the lowest row take the corner's shape (`KeyboardBarGeometry.shapedSurfaces`), loose icons move inward inside their cell. Views keep their bounds, so touch areas stay.
3. **Draw** (`drawOver`). Light guides and quiet row details are drawn over the children, inside the chrome's display clip. Keys and content in reach of the glow hide it, as keys stand above the panel, so the glow lights only the panel. The light guides use `LightGuidePainter`, which the LED strip uses for glowing themes too. A long press on a light guide toggles Slim on free panel; while guides are drawn, the chrome offers the same long press as an accessibility action.

When the bottom row is also the first row (no suggestions row above), the segments above the outer keys move into the corners like on SYM pages, so the chrome needs no extra height above the keys.

The geometry core is `inputmethod/bar/ContourGeometry.kt` (pure Kotlin, JVM-tested): `Polyline` provides arc length, slicing and offsets; `ContourSide` derives the outer key's edge and the light guide from the calibrated display edge. Key surfaces come from the contour bar through `KeyboardBarGeometry.keyShapes`, their look through `KeyboardBarGeometry.keyPainter`. `BarChrome` is the seam that key drawables and row canvases use to find the geometry.

## LED segments

The corner is divided into equal units with equal joints. Titan 2 Elite (`ContourShell.TITAN_2_ELITE`), from its modifier map:

| Side | Above the outer key | Corner |
|---|---|---|
| Left | Alt | Shift |
| Right | Sym | Shift (two units), Ctrl at the Fn key |

## LED design rules

The outer element of the bar row the corner meets is the **reference element**: a key, or the outer suggestion tile when suggestions come last. Its inner edge is the vertical through its inner side.

1. **Bounded by the reference element.** What a guide paints, round cap and groove included, ends in line with the element's inner edge and, unless it frames the key, does not rise above the element's top. This holds in both styles, on every panel and with every theme. Only the halo of a lit guide fades out past these lines. A guide's painted width is its groove on glowing themes (`LightGuidePainter.GROOVE_SCALE` times the stroke) and its stroke otherwise. On the Arc bar the bound is `KeyboardBarGeometry.contourRail`, which trims by the painted width (`ledBodyWidth`) and not by the lit line; `ContourShellTest.theArcsEndInLineWithTheirKeysInnerEdgeAndTop` checks both lines. Its tolerance of 0.75 px is not to be widened.
2. **Framing guide** (contour bar, room above the outer key). The guide runs from the key's inner edge along its top, around the corner and along the bottom to the inner edge again.
3. **Corner guide** (contour bar; the outer element is the first row or a suggestion tile, or the row above crowds it). The guide is a corner arc. It starts at the reference element's top height, or at the bar's top when that is higher, and ends where the corner flattens to less than 15° from the horizontal (`ContourShell.FLAT_DEGREES`), or at the inner edge if that comes first. No LED lies on the straight bottom edge.
4. **One continuous line.** The guide is parallel to the key outline everywhere, without a kink.
5. **On the display.** Every painted guide pixel lies on the visible display.
6. **No extra height.** No row grows for a guide.

The halo of a lit Arc rail fades out above the rail's end: the LED strip reaches up by the halo's reach (`KeyboardBarGeometry.ledGlowTop`) in the free band above the row, and the content above the row ends it (`ImeChromeLayout.updateLedConstraintTop`). `ContourShellTest.aLitArcFadesOutAboveItsEndInsteadOfBeingCutByTheStrip` checks that no hard edge remains.

## Tests

`ContourShellTest` (renders to `app/build/contour-render/`), `ContourGeometryTest` and `ModifierLedLayoutTest`, all in the `ime-integration` topic.
