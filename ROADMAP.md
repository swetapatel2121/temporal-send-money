# Temporal Send Money Roadmap

Temporal Send Money is a small demo that shows what [Temporal](https://temporal.io) does. You send Sam $50, and halfway through, the app crashes. The money has left your account, but Sam doesn't have it. Start the app again, and the transfer picks up where it stopped: Sam gets the money.

**No real money is involved.** The bank is a small fake one that's part of this project, and both people, Sweta and Sam, start with $500 that doesn't exist. The crash is real: it kills the program doing the transfer.

## Requirements

- [ ] You can send Sam some of your pretend money.
- [ ] The app asks "Is this you?". If you don't confirm within 2 minutes, the transfer is cancelled.
- [ ] The money leaves your account, then arrives in Sam's, and you both get a notification.
- [ ] If Sam's bank is down, the app keeps trying until it's back.
- [ ] If Sam's account is closed, the money comes back to you.
- [ ] You can crash the app at any point and start it again, and the transfer finishes. No money is lost, and nobody is charged twice.

## How a transfer works

1. You send $50.
2. The app asks "Is this you?" and waits up to 2 minutes.
3. It takes $50 from your account.
4. The money is on its way for 5 seconds. This pause is there so you have time to press **Crash**.
5. It puts $50 in Sam's account. If that can never work, it puts the money back in yours.
6. It notifies you both.

## Design

There are three programs, so that crashing one doesn't take the others down:

| Program | What it does | Port |
|---|---|---|
| Worker | Runs the transfer. This is the one that gets crashed. | none |
| Fake bank | Keeps the two balances and the notifications | 7081 |
| HTTP server | Serves the page and its API, and starts and crashes the worker | 7080 |

- **Nothing on the page needs the worker.** Balances come from the bank. Sending, confirming and reading the steps go to Temporal, which answers even while the worker is dead. That's why the page can still show the transfer after a crash.
- **The steps come from Temporal's event history,** not from a query, because queries need a running worker. The page shows exactly what Temporal wrote down.
- **Confirming is a signal,** not an update, for the same reason. An update waits for the worker to answer, while a signal is stored until a worker is back.
- **There's one transfer at a time,** always with the workflow ID `send-money`. Temporal refuses to start a second one while the first is running, and the server can always find the current transfer without remembering anything.
- **Every bank call has its own ID,** made from the workflow's run ID and the step, like `<run id>-withdraw`. If the worker crashes during a call, Temporal makes the call again, because it can't know whether it worked. The bank sees the same ID and doesn't move the money twice.
- **Some failures are worth retrying and some aren't.** "Sam's bank is down" is retried every 2 seconds at most, so the money arrives soon after the bank is back. "Account closed" and "not enough money" are final.
- **Money is in whole dollars.** Whole numbers are always exact, while decimals like 0.10 aren't, and the demo only sends round amounts.
- **The waiting times are part of the workflow's input,** so tests and demos can use shorter ones.

## API

```
GET  /api/state                              → 200 State      everything the page shows
POST /api/transfer  { from, to, amount }     → 201 State      send money
POST /api/transfer/confirm                   → 202            "Yes, it's me"
POST /api/transfer/cancel                    → 202            "No, cancel it"
POST /api/worker/crash                       → 202            kill the worker
POST /api/worker/start                       → 202            start it again
PUT  /api/accounts/{name}/status { status }  → 200 State      "open", "down" or "closed"
POST /api/reset                              → 200 State      stop any transfer, back to $500 each

State = {
  accounts: [
    { name: "Sweta", balance: 450, status: "open", notifications: [] },
    { name: "Sam", balance: 500, status: "open", notifications: [] }
  ],
  worker: "crashed",
  transfer: {
    from: "Sweta",
    to: "Sam",
    amount: 50,
    status: "on-its-way",
    confirmBy: null,
    attempt: 0,
    lastError: null
  }
}
```

- `accounts` comes straight from the bank. An account's `status` is `open`, `down` (its bank isn't answering) or `closed`.
- `worker` is `running` or `crashed`.
- `transfer` is `null` until the first transfer, and after a reset. While one is running, its `status` is `confirming`, `withdrawing`, `on-its-way`, `depositing`, `refunding` or `notifying`. It ends as `arrived`, `refunded`, `cancelled`, `expired` or `not-enough-money`, or as `failed` if something stopped it.
- `cancelling` and `expiring` mean that the answer was no, or that the time ran out, but the worker hasn't ended the transfer yet. They only last while the worker is dead.
- `confirmBy` is when the time to confirm runs out. It's only there while the transfer is waiting for an answer, and the clock starts once the worker has asked.
- `attempt` and `lastError` describe the bank call being retried, so the page can say "Sam's bank is down. Try 4…".
- The page fetches `/api/state` every half second.
- Errors come back as `{ error }`: `400` for an amount that isn't a whole number above zero or a name the bank doesn't know, `409` for starting a second transfer or answering one that isn't waiting, and `503` if the bank or Temporal isn't running.

### The bank's API

The worker calls this to move money, and the HTTP server to read the balances. The page never calls it directly.

```
GET  /accounts                                       → 200 [Account]
POST /accounts/{name}/withdraw       { id, amount }  → 200 the account
POST /accounts/{name}/deposit        { id, amount }  → 200 the account   a refund is a deposit too
POST /accounts/{name}/notifications  { id, message } → 200 the account
PUT  /accounts/{name}/status         { status }      → 200 the account   "open", "down" or "closed"
POST /reset                                          → 200 [Account]
```

- `{name}` is `Sweta` or `Sam`.
- The same `id` counts once. Asking again gets the same answer without moving the money again.
- `503` means that account's bank is down, so try again. Everything else can never work: `409` for not enough money or a closed account, `404` for an unknown account, and `400` for a bad request.
- If the money already reached Sam, asking again still answers `200` after the account closes. Otherwise the transfer would refund money that Sam already has.

## Build plan

Each step is its own PR.

- [x] 1. Project setup (backend): Maven with the Temporal SDK, a worker, and an empty `SendMoneyWorkflow` that can be started from the Temporal CLI. One passing test, a Makefile, and tests running on GitHub.
- [x] 2. The fake bank (backend): two accounts with $500 each, withdraw and deposit, and a status for each account: open, down or closed. Asking twice with the same ID moves the money once. It can be tried with `curl`.
- [x] 3. The transfer (backend): the workflow takes the money, waits 5 seconds, gives it to Sam and notifies you both, using activities that call the bank. It retries while Sam's bank is down. Killing the worker by hand and starting it again finishes the transfer.
- [x] 4. "Is this you?" and refunds (backend): the workflow waits for a confirm or cancel signal for up to 2 minutes, and puts the money back if Sam's account is closed. Tests cover each ending, with the 2 minutes skipped.
- [x] 5. HTTP API and the crash button (backend): the routes above. The server starts the worker as a separate program, so crashing it can really kill it. The whole demo can be run with `curl`.
- [ ] 6. The page (frontend): two phones side by side with their balances, the transfer's steps lighting up, and buttons to crash the worker, start it again, and take Sam's bank down. While money is in between, it shows how much is missing.

Step 6 only needs the API above, so it can be built against a fake one while the backend steps are in progress.

## Things to try

- Crash the worker while the money is on its way, count to ten, and start it again.
- Crash it before confirming, press "Yes, it's me" while it's dead, then start it.
- Take Sam's bank down, send money, and crash the worker while it's retrying. Start the worker, then bring the bank back.
- Crash the worker in the middle of a bank call. This one takes longer to recover, because Temporal waits for the call's time limit before trying again. Check that the bank was asked twice but moved the money once.
- Crash it during a refund.
- Open the transfer in the Temporal Web UI and find each of these in its event history.

## Being fair to ordinary code

Temporal isn't the only way to survive a crash. Without it, you could:

- save each step to a database
- look for unfinished transfers every time the app starts
- write your own retries and time limits

With Temporal, you don't have to write those parts. You write the transfer as simple steps (take the money, wait, give it to Sam), and Temporal does the saving, the restarting and the retrying.

## Later

- [ ] Send from Sam's phone too, in the other direction.
- [ ] Several transfers at once, each with its own workflow ID.
- [ ] Kill the Temporal server as well as the worker, and show that the transfer still finishes.
