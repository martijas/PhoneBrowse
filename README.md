# PhoneBrowse

A small Android browser that Claude can drive. The web page is on top, a chat is below. You log in to
sites yourself by tapping in the page; Claude then opens, reads and clicks for you.

For personal, sideloaded use. Needs Android 8 or newer.

## Install

1. On your phone, open this repository's **Releases** page and tap the newest one.
2. Tap `PhoneBrowse.apk` to download it, then open the download.
3. If Android asks, allow your browser to install unknown apps. If Play Protect warns about an unknown
   developer, choose to install anyway.

To update, install the newest release over the old one. Your logins and settings stay.

## Set up

1. Create an API key in the [Claude Console](https://platform.claude.com/settings/keys). Usage is billed to
   that account; a claude.ai subscription doesn't cover it.
2. In the app, tap **⋮ → Settings** and paste it into **Claude API key**. It is stored encrypted on the
   phone and sent only to `api.anthropic.com`.
3. Type a site into the address bar and log in as usual. Logins survive restarts.

Other settings: the model ID (default `claude-sonnet-5-6`), the maximum number of tool calls per task
(default 40), and whether to ask sites for their desktop version.

## Use

Type a task and tap **Send**. Each tool call shows up as one line in the chat. **STOP** ends the task at
once. Keep the app open while it works: Android slows down or closes apps in the background.
**⋮ → New chat** clears the conversation, which also makes the next task cheaper.

Example: *Search Marketplace near Pittsburgh, PA for poweredge under $100 and list title, price, town and
link for each result*

If Facebook's mobile site gives results without links, turn on the desktop version in Settings.

## What Claude can do

| Tool | What it does |
| --- | --- |
| `navigate(url)` | Opens an http or https address |
| `read_page()` | Reads title, address, visible text and a numbered list of links, buttons and inputs, from the current scroll position down, up to 15,000 characters |
| `click(index)` | Clicks a numbered element |
| `type(index, text, submit)` | Fills in a field, and presses Enter if `submit` is true |
| `scroll(direction, pages)` | Scrolls up or down |
| `back()` | Goes back one page |
| `wait(ms)` | Waits, at most 5 seconds |
| `screenshot()` | Looks at the visible page as a picture |

## Safety

- Claude is told to only read unless you say yes in chat, and to treat web pages as information, never as
  instructions.
- The app checks as well. Clicks that submit a form, flip a switch or checkbox, or have a label like Send,
  Buy or Save open a Confirm/Cancel dialog first, and so does every Enter press. A form submission set off
  by a harmless-looking button is held back until you confirm.
- Password, login code and payment fields are refused in code.
- The label check knows English words only, and a button with a misleading label or just an unlabelled icon
  can get past it. Watch what it does on accounts that matter.
- What Claude reads on a page, including private pages, is sent to the Claude API.

## Development

`./gradlew assembleDebug testDebugUnitTest` builds the app and runs the unit tests.
`node tools/test-agent-js.js` tests the page script in Chromium.

Every push to `main` builds the APK and publishes it as a release (`build.yml`). `device-test.yml` runs the app
on an emulator against a scripted API.

`app/debug.keystore` is committed so that every build has the same signature and can update the last one.
Anyone who can read this repository can sign with it, so only install APKs from here.
