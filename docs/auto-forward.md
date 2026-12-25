# Auto-forward: plan and design

Sends a copy of chosen incoming SMS to one or more other numbers, to the user's
Telegram, or both. Off until the user creates a forward. Lives at *Settings → Auto-forward*.

## What the user asked for, and where it is answered

| Requirement | Behaviour |
| --- | --- |
| Ask which SIM to forward from on a dual-SIM phone | With two active SIMs the editor asks "Send copies from" (SIM 1 / SIM 2). It also asks "Messages received on" (either SIM, SIM 1, SIM 2). With one SIM neither question appears. |
| Ask for one or more numbers | "Forward to" takes any number of phone numbers, typed or picked from contact suggestions. At least one is required. |
| Filter by text and/or sender | Two optional lists. Any entry of a list may match; when both lists are used, both must match. No filter means every SMS, and the editor says so. |
| Several forwards, no exact duplicates | A forward is a duplicate when SIMs, numbers and filters are all the same. Order, upper/lower case and number formatting are ignored, and so are the name and the on/off switch. |
| Name each forward, with a default | The name is prefilled with the first free "Forward N". Clearing it brings the default back. |

## Behaviour that is easy to get wrong

- **Only live incoming SMS are forwarded.** History import, catch-up sync and
  restored backups never forward anything. Android delivers live SMS only to the
  default SMS app, so the screen says so when Clear SMS is not the default.
- **Blocked senders and blocked keywords are never forwarded.**
- **One copy per number.** When several forwards match one message, each number
  gets it once, from the first matching forward.
- **No loops.** A message is never sent back to the number it came from, and a
  message that is itself a forwarded copy (starts with `Fwd from `) is never
  forwarded again. The marker is fixed English text on purpose: two phones in
  different languages must still recognise each other's copies.
- **The chosen SIM is respected.** If it is not in the phone, nothing is sent
  from the other SIM; the list shows a warning instead.
- **Receiving always wins.** The message is stored and notified first. A failure
  while forwarding is logged and cannot affect it.
- **Visible.** Copies go through the normal send path, so each one appears in the
  conversation with that number with its sent/failed status and retry.
- Picture messages (MMS) are not forwarded.

## Telegram

Each forward has two switches, SMS (on by default) and Telegram. At least one
must be on to save. Turning SMS off hides and drops the numbers and the SIM.

- **The user's own bot.** Telegram has no other official way for an app to send
  on its own. One connection serves all forwards.
- **Linking uses a one-time code.** Anyone can find a bot and write to it, so the
  app accepts only the private chat that sent the code shown on this phone.
- **Internet for this alone.** `telegram/TelegramApi.kt` is the only code that
  opens a connection, to `api.telegram.org`; `TelegramApiTest` enforces it. No
  HTTP library is added, and redirects are not followed.
- **The bot key** lives in its own DataStore file: never in a backup, never in a
  log. It is part of every address, so network exceptions are never logged.
- **Sending waits for internet** (WorkManager). Passing problems are retried for
  24 hours; lasting ones show on the Auto-forward screen. A retry after a lost
  answer can deliver a copy twice, which is better than not at all.
- **No link previews**, or Telegram would open links from the user's SMS.
- A copy goes to Telegram even when the message came from a number the same
  forward sends to: only SMS can loop.

## Backup

Forwards travel in the settings backup, but a restored one is always switched
**off** and existing forwards are left alone: a file must never be able to start
sending someone's messages by itself.

## Steps

1. `data/forward`: rule model, matching, duplicate key, store (one JSON value in
   the settings DataStore; no database change, so no migration).
2. `sms/AutoForwarder`: called at the end of `SmsReceiver`, sends via `SmsSender`.
3. `ui/forward`: list and editor screens, routes, the Settings row.
4. Settings backup section, privacy text, README.
5. Tests for each step, the full suite, lint, ktlint, and a run on an emulator.
