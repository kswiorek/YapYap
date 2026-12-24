# Greenfield

Features that need a proper design before any code ([why](../README.md#greenfield-or-brownfield)), in the order to take
them.

| # | Feature                                             | Stage     | Waits for                                             |
|---|-----------------------------------------------------|-----------|-------------------------------------------------------|
| 1 | [Edit and delete](edit-delete/README.md)            | Questions | —                                                     |
| 2 | [Message storage](message-storage/README.md)        | Questions | 1, which decides what a message without content is    |
| 3 | [Self room](self-room/README.md)                    | Questions | —                                                     |
| 4 | [Custom emoji and stickers](custom-emoji/README.md) | Questions | —                                                     |
| 5 | [Multiple networks](multiple-networks/README.md)    | Questions | not placed by the owner yet                           |
| – | [iOS](ios/README.md)                                | Questions | runs alongside the others                             |

## Stages

1. **Questions.** `README.md` holds what the feature is, what it attaches to and what has to be decided.
2. **Design.** `design.md` answers them, over as many rounds as it takes. Rejected options stay in it with the reason.
3. **Approved.** The owner has agreed to the design. No code before this.
4. **Plan.** `plan.md` splits it into steps that each leave the app working.
5. **Built.** The design becomes a module doc, the plan moves to [`history/`](../history/README.md) and the row goes.

A new feature gets a folder with a `README.md` in the shape of the others, and a row here.
