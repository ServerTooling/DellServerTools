# Copy chat messages (Android and Windows)

## Goal

Let the user copy their own messages and Claude's replies in the chat screen, either the whole message or just part of it, in both the Android app and the Windows app. Right now neither app allows this: the message text can't be selected and there is no Copy action.

## Behaviour

### Windows app (`windows/.../desktop/claude/ClaudeChatScreen.kt`)

- Text in both user messages (`UserBubble`) and Claude's replies (`ReplyBlock`) can be selected with the mouse. Dragging selects part of a message. Ctrl+C copies the selection, as does the usual right-click Copy.
- Right-clicking a message also offers **Copy message**, which copies the whole message.
- The existing reaction gesture keeps working.

### Android app (`android/.../ui/ClaudeChatScreen.kt`)

- Long-pressing a message (user messages and Claude's replies) opens the existing row of reaction emojis, with two new actions:
  - **Copy** puts the whole message on the clipboard and shows a short "Copied" confirmation.
  - **Select text** switches just that message into selectable text, with Android's own selection handles and Copy menu, so the user can copy part of it. Tapping outside the message or scrolling it away switches it back.
- Long-pressing a user message shows Copy and Select text only, since user messages can't be reacted to.

### Shared rules

- "Copy message" always copies the full text, even when the message is shown folded (long user messages are shortened with `LongMessage.preview`) or the "Full answer" section is collapsed.
- On a voice reply, Copy copies the whole answer, which is the spoken part followed by the full answer.
- The pasted text is the message as written, in Markdown. It is not the rendered layout.
- The partial reply still being written ("Claude is writing…") cannot be copied until it is complete.

## Out of scope

- Selecting text across several messages at once.
- Sharing messages to other apps (Android share sheet).
- Copying attachments. Attached file names are not included in the copied text.

## Tests

- Windows (Compose UI tests, alongside `SpeakUiTest`):
  - Right-click "Copy message" on a user message and on a reply puts the full text on the clipboard, including a folded long message.
  - Reply text sits inside a selection container (check its semantics).
- Android (Compose UI tests):
  - Long-press on a reply shows the emojis plus Copy and Select text. Copy puts the full text, including collapsed details, on the clipboard.
  - Long-press on a user message shows Copy and Select text but no emojis.
  - Select text makes that message selectable, and tapping elsewhere restores the reaction long-press.
  - Reacting still works after the change.
