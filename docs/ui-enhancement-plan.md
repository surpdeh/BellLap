# UI enhancement plan

Tracked in [#83](https://github.com/surpdeh/belllap/issues/83). This plan turns the feedback in [#77](https://github.com/surpdeh/belllap/issues/77) into a set of changes to the Setup, Standby, Settings and Review screens. It was written against `main` at `0f00fea` (after F20 and F21 merged).

The Setup layout is option **C, camera rail**. It was chosen from three clickable prototypes ([comparison page](https://claude.ai/artifact/7X4wCMtV71EWdK72WZri25)). The prototype is throwaway HTML. The real build follows this plan.

## Goal

A race official sets up the phone at the finish line, sets the line and starts standby, and is never offered a step that does not work yet. Each screen shows one main action in a fixed place. Destructive and rare actions sit apart from it.

## What is wrong today

The list below describes `main` at `0f00fea`.

Setup (`app/src/main/kotlin/net/belllap/ui/SetupScreen.kt`):

1. The `SETUP` chip at the top left does nothing.
2. **Finish line** turns into **Done**, but **Detect line**, **Review** and **Report a problem** stay on screen while the line is edited.
3. Line edits apply at once through `onFinishLineChange`. There is no Cancel.
4. **Standby** works with no finish line. `SessionController.onFrame` then drops every frame (`line == null`), so the race records but no crossing is ever marked. Nothing on screen says so.
5. **Report a problem** has the same style as the race controls, in the same stack.
6. Four buttons, five while editing, stack down the left edge in landscape and cover the part of the preview used for aiming.

Standby (`StandbyScreen.kt`):

7. **Review** at the top right has the same filled style as the main action.
8. One tap on **Stop** ends a session in ARMED or ACQUISITION, so a stray tap can lose the finish.

Settings (`SettingsOverlay` in `SetupScreen.kt`):

9. Sixteen controls sit in one scroll. Only the labels above some of them break it up.

Review (`:review`):

10. The player has 11 buttons in five rows under the video (`review_player.png`). **Delete mark** wraps to two lines and has the same style as **Move here**.
11. **Prev**, **-1**, **+1** and **Next** do not say whether they step a frame or a finisher.
12. The list says **Close**, while the player and the finish list say **Back**, for the same action.
13. The player has one fixed column layout. In landscape the video gets little height.

## Target design

### Setup: camera rail

- Remove the `SETUP` chip.
- Put a rail on the right edge in landscape and on the bottom edge in portrait. The rail holds, in order, **Settings**, **Line**, a large round **Standby** button in the shutter position, and **Review**.
- Standby is disabled until `settings.finishLine != null`. While it is disabled, the **Line** button is highlighted and a hint reads "Set the finish line to unlock standby".
- Show **Report a problem** as a small, quiet button in the corner opposite the rail.
- Line edit mode:
  - Hide every other control, including the settings panel.
  - Show the tip "Touch and drag to set the finish line" at the top.
  - The rail becomes **Cancel**, **Set** (in the shutter position) and **Auto**. **Clear** shows while a draft line exists.
  - Edits change a draft line only. **Set** saves the draft through `onFinishLineChange`. **Cancel** drops the draft. The system back gesture does the same as **Cancel**.
  - **Auto** runs the existing detection (`onDetectLine`) into the draft and shows `detectMessageFor` in the tip. The top-level **Detect line** button goes away.
  - **Set** is disabled while the draft is empty.

### Standby

- Keep the mode chip, because the mode changes on its own. Colour it by mode: STANDBY neutral, ARMING and ARMED amber, ACQUISITION red.
- Make **Review** an outlined button.
- In ARMED and ACQUISITION, ask for confirmation before **Stop** ends the session. In STANDBY, **Stop** acts at once.

### Settings

- Group the controls under five headings:
  - **Camera**: camera, resolution and frame rate.
  - **Detection**: bell detection, bell sensitivity, flag detection and flag timeout.
  - **Alerts**: armed beeps, crossing beeps, stand-down chime and alert volume.
  - **Volume keys**: the up and down actions.
  - **Advanced**: screen lock and the self-test.
- Keep every control and its test tag.

### Review

- Use one top bar on the list, the player and the finish list. It has a back arrow at the top left, then the title. The system back gesture does the same as the arrow.
- Player top bar actions are **Finish list** and a **Share** menu with **Share frame** and **Share zoomed**.
- Label the transport row "◀ Finisher", "−1 frame", "+1 frame" and "Finisher ▶".
- Mark actions show in one row: **Add mark**, **Move here** and **Note**. Show **Delete mark** apart from them, with a red outline.
- In landscape, put the video on the left and the controls in a column on the right.

## Delivery

Each step is one PR that ends in a check. Steps 1 to 3 change Setup and go in order. Steps 4 to 6 do not depend on each other or on steps 1 to 3. Step 5 edits `SetupScreen.kt`, so rebase it after step 3 if both are open at the same time.

1. **Line edit mode with draft, Set and Cancel.** Add the draft state, hide other controls while editing, add the tip, and move detection into edit mode. Unit tests: Cancel restores the saved line, Set saves the draft, Set is disabled on an empty draft, and back cancels. Re-record `setup_finish_line_editing.png` and `setup_detect_line.png`.
2. **Standby gated on the finish line.** Disable Standby with no line and show the hint. Update the androidTests that tap `STANDBY_BUTTON` (`StandbyBellNowTest`, `AcquisitionRecordingTest`) to set a line first. Unit test: Standby is disabled with no line and enabled with one.
3. **Camera rail layout.** Move the controls into the rail for both orientations. Remove the `SETUP` chip and move **Report a problem**. Keep every existing test tag, so tests find the same nodes. Re-record the Setup screenshots in landscape and portrait.
4. **Standby screen.** Add the mode colours, the outlined Review button and the Stop confirmation. Unit test: Stop in ARMED needs the confirmation, and Stop in STANDBY does not. Re-record the `standby_*.png` screenshots.
5. **Settings grouping.** Add the headings and keep the order of the controls. Re-record `setup_settings_overlay.png`.
6. **Review screens.** Add the shared top bar, the new labels, the mark row and the landscape layout. Keep the `ReviewTags` values. Re-record the `review_*.png` screenshots and add a landscape player screenshot. `ReviewPlayerTest` must pass on the CI emulator.

Each PR runs `scripts/precheck.sh` and the tier 1 checks in `verify-belllap`, and puts the before and after screenshots in its **Verification** section.

## Decisions and open questions

- Standby needs a finish line. A bell-only session without crossing marks is not supported. If officials ask for one, add an explicit "Record without line" setting instead of removing the gate.
- The rail moves to the bottom edge in portrait. The prototype shows only landscape, so check the portrait screenshots in step 3 before merging.
- Mode colours must keep a contrast ratio of at least 4.5:1 for the chip text.
- Out of scope: onboarding, the bug report screens, and the debug Replay screens.
