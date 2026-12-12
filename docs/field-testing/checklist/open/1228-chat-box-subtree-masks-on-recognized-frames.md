status: active
issues: #1228

- **A recognized chat frame masks the whole compose box, children included (#1228).**
  Needs a dash where you type in the DoorDash chat (a draft left in the box while the screen redraws is enough). Watch
  the pull's recognized `chat_conversation` envelopes and any click envelope whose `screenTarget` is
  `chat_conversation`. How to tell it works: the box node (`message_input`, an `EditText`, or a node with
  `editable: true`) and every node under it read `[redacted]` in each field they carry, the hint included; the
  frame still lands under `chat_conversation/`, not `UNKNOWN/`. A readable draft anywhere in a recognized chat envelope, or a chat frame that
  falls to `UNKNOWN/`, is the thing to report.
  - Issue: #1228. Confirmed: 0/2 (awaiting field validation)
