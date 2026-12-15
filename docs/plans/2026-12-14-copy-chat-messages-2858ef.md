# Plan: copy chat messages (Android and Windows)

Spec: `docs/specs/2026-12-14-copy-chat-messages-design.md`.

Readings of the spec (simplest reading, no questions asked):
- A reply's text on screen is Claude's Markdown with the `<spoken>` tags removed, so it already is "the spoken part
  followed by the full answer": Copy copies that text once, never the spoken sentence twice.
- The copied text comes from one shared helper in `core/claude` (`ChatCopy`), so both apps copy exactly the same thing;
  the partial reply has no copy text and gets no Copy, Select text or selection.
- Android's "Copied" confirmation is a short line under the message (a few seconds), not a system toast, so the same
  E2E test runs under Robolectric and on a device.
- Android's Select text wraps that one message in a `SelectionContainer` (tagged `msg-selectable`); the user then
  long-presses or drags in it as in any Android text. The emoji row keeps its tag `msg-react-row`; the whole action
  row is `msg-actions`, with `msg-copy` and `msg-select`.
- Windows: the message text sits in a `SelectionContainer` (tagged `msg-selectable`) whose right-click menu gets a
  "Copy message" item next to the usual Copy; the "React" link stays as it is.

Steps:
- [x] Shared `ChatCopy.text(item)` in `core/claude` with unit tests: a user message's full text (folded or not), a reply's Markdown, a voice reply's whole answer, nothing for the partial reply.
- [x] Windows: failing UI test `ChatCopyUiTest`: right-click Copy message on a user message, a folded long one, a reply and a voice reply with the Full answer collapsed; reply text inside a selection container; no Copy message on the partial reply.
- [x] Windows: selectable message text with a "Copy message" right-click item in `UserBubble` and `ReplyBlock`; the new test (with a check that the React link still opens the emoji) and `ClaudeUiTest` pass.
- [x] Android: failing E2E tests in `ClaudeChatE2ETest`: long-press a reply shows emojis, Copy and Select text; Copy of a voice reply with collapsed Full answer puts the whole text on the clipboard and shows Copied; long-press a user message shows Copy and Select text but no emojis, and copies a folded message whole; Select text makes it selectable and tapping elsewhere restores the long-press.
- [x] Android: long-press action row (emojis when reactable, Copy, Select text) on `UserBubble` and `ReplyBlock`, Copied line, Select text mode that ends on a tap outside the message or when it scrolls away; the new tests and the reaction tests pass.
- [x] Full checks: `./gradlew test` in `windows/`.
- [x] Full checks: `./gradlew testDebugUnitTest` in `android/`.
- [x] Privacy scan: `pve-runners/scripts/privacy-scan.sh`, no new hits.
