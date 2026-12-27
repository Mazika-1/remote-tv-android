# Remote — one-tap Vizio TV remote (Android)

Turns on your Vizio TV and opens the streaming app for the show you're
watching, with one tap. Also a full remote (d-pad, volume, playback).

**Download:** grab the latest APK from
[Releases](https://github.com/Mazika-1/remote-tv-android/releases/latest),
open it on your phone and tap to install.

## How it works

1. **Pick your TV.** The app searches your WiFi and lists the Vizio TVs it
   finds by name (e.g. "Living Room TV"). Tap one, then type the PIN shown
   on the TV. You can pair several TVs and switch between them by tapping
   the TV name at the top.
2. **Add a show.** Enter its name and pick the app (HBO Max, Paramount+,
   Netflix…). Popular apps work without any setup.
3. **Teach Play the way to the episode (once).** Tap *Make Play go to the
   episode*. The app opens the streaming app on the TV. Using the buttons
   on your phone, pick the show from **Continue Watching** and start it.
   Then tap Save.
4. **Tap ▶.** The TV turns on, the app reopens fresh, your recorded steps
   run, and the episode is paused at the start. Tap ▶ on the show card
   when you're ready to watch.

### Three ways Play can get to your episode

Tap *Make Play go to the episode* on a show (or Edit → Change):

- **Cast from your phone (most reliable).** Paste the show's share link
  from the streaming app on your phone. Play turns on the TV and opens the
  show in that phone app. You tap **Cast**, then **Play**. The streaming
  service tracks your episode, so it's always right.
- **Hands-free.** Record the button presses from the app's home screen to
  your show once. Play repeats them on the TV and pauses at the start. It's
  fully automatic, but a changed menu or slow loading can trip it up
  (**Settings → My TV is slow** helps).
- **Just open the app.**

Vizio TVs let other apps *open* a streaming app, but HBO Max and most
others don't accept an "open this episode" command, which is why there's
no fully automatic direct link.

### Automatic episode tracking

Each show can move to the next episode on its own: **every night**, **only
nights you watch**, or **off**. **Next season** sets the episode back to 1
and adds 1 to the season. The day changes over at 4 AM. Every automatic
change pops up a message with an **Undo** button.

## On your watch (Wear OS)

`Watch-Remote-vX.apk` in the same release is a remote for your watch. It talks to the TV
itself over WiFi (the watch turns its WiFi on for it), so it works even if your phone is in
another room. Your paired TVs and shows copy over from this phone app automatically whenever
they change or the phone app opens.

- **Reaching the TV:** each press goes the quickest way that works: straight over WiFi if
  the watch is on WiFi, otherwise through the phone over Bluetooth (phone app 3.2+ passes it on
  to the TV), then over the watch's WiFi once it's on; if the TV still doesn't answer, the
  watch searches the WiFi for it (its address may have changed). Only then does it show a problem.
- **The app:** a round remote (arrows around OK, Back, Home, Mute, Power); turn the
  crown for volume. Your shows are listed: tap one and it plays the same way as on the phone
  (turns the TV on, opens the app, follows the recorded steps, pauses at the start). Shows set
  to "Cast from your phone" just open their app from the watch.
- **The tile:** your show (pick it in the watch app's Settings; "Shows on tile: 2" for two)
  that plays with one tap, Mute and OK buttons that work right from the tile, and a Remote
  button for everything else. Stop during Play opens the remote.
- **Phone alert:** a buzz of its own when your phone disconnects (left behind, out of range,
  turned off). Lots of settings: buzz pattern and strength, repeats, wait a few seconds first
  (ignores blips), whether "only on WiFi" counts as gone, reminders, a soft buzz when it's
  back, quiet in Do Not Disturb, while charging or in quiet hours, and a Recent list. It costs
  almost no battery: the watch wakes the app only when the phone connection changes (the phone
  app 3.1+ announces itself as "remote_phone" for this).
- **Installing:** on the watch, turn on Developer options and Wireless debugging, then
  `adb install Watch-Remote-vX.apk` (on Hany's computer: double-click "Install watch remote"
  in Documents\Remote TV).

## Troubleshooting

- **"Couldn't reach the TV" when it's off:** turn on *Quick Start* on the
  TV (Menu → System → Power Mode) so it can be woken over WiFi.
- **TV not found:** make sure the phone and TV are on the same WiFi. You
  can also type the TV's IP (Menu → Network → Network Connection).
- **Wrong app opens:** Settings → Streaming apps → Re-link, with the right
  app open on the TV.

## Connection

When the TV doesn't answer, the app finds out in a few seconds rather than ~20 (short
connection wait, only the TV's known port, one quick retry), searches the WiFi in a couple of
seconds if the TV moved, keeps the connection to the TV open between button presses, checks
the TV again as soon as the phone is back on WiFi or the app is opened, and a button pressed
while the TV seemed unreachable reconnects and then goes through instead of failing.

## Building

GitHub Actions builds both APKs and publishes a release on every push (see
`.github/workflows/release.yml`). The release tag comes from `versionName`
in `app/build.gradle`. Locally: `gradle :app:assembleDebug :wear:assembleRelease`
(Gradle 9.4, Android SDK 37). Watch screenshots and a fake-TV test of Play:
`gradle :wear:recordRoborazziDebug` (pictures in `wear/build/shots/`).
