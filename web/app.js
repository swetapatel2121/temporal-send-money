// The Send Money page. It asks the server for everything it shows twice a second (see "API" in ROADMAP.md).
// Nothing here needs the app to be running, so the page keeps working after a crash.

const REFRESH_MS = 500;
// Both accounts together. When there's less, the rest is in between: taken from one and not yet given to the other.
const ALL_THE_MONEY = 1000;
// What a transfer can end as. It's still going with any other status.
const ENDINGS = ["arrived", "refunded", "cancelled", "expired", "not-enough-money", "failed"];

const state = {
    latest: null,        // the last answer from the server
    fetches: 0,          // to tell an old answer that comes in late from a new one
    shownFetch: 0,
    busy: false,         // whether a button's request is on its way
    crashed: false,      // whether the app crashed during this transfer
    actionError: null,   // why the last button didn't work, until another one is pressed
};

const $ = id => document.getElementById(id);

// ---- talking to the server ----

async function api(method, path, body) {
    let response;
    try {
        response = await fetch(path, { method, body: body ? JSON.stringify(body) : undefined });
    } catch {
        throw new Error("The server isn't running. Start it with: make server");
    }
    const text = await response.text();
    const data = text ? JSON.parse(text) : null;
    if (!response.ok) throw new Error(data?.error ?? `The server answered ${response.status}`);
    return data;
}

async function refresh() {
    const turn = ++state.fetches;
    let latest = null;
    let error = null;
    try {
        latest = await api("GET", "/api/state");
    } catch (e) {
        error = e.message;
    }
    if (turn < state.shownFetch) return; // a newer answer is already on show
    state.shownFetch = turn;
    showError(error ?? state.actionError);
    if (latest) {
        state.latest = latest;
        render();
    }
}

async function keepRefreshing() {
    await refresh();
    setTimeout(keepRefreshing, REFRESH_MS);
}

// Runs what a button does, then shows the result right away. The buttons wait meanwhile.
async function act(action, onError = message => state.actionError = message) {
    if (state.busy) return;
    state.busy = true;
    state.actionError = null;
    renderBusy();
    try {
        await action();
    } catch (error) {
        onError(error.message);
    }
    await refresh();
    state.busy = false;
    renderBusy();
}

// ---- what the buttons do ----

$("send-form").addEventListener("submit", event => {
    event.preventDefault();
    const text = $("amount").value.trim();
    if (!/^[1-9]\d*$/.test(text)) {
        showSendError("Enter whole dollars, like 50");
        return;
    }
    showSendError(null);
    act(() => api("POST", "/api/transfer", { from: "Sweta", to: "Sam", amount: Number(text) })
        .then(() => state.crashed = false), showSendError);
});
$("amount").addEventListener("input", () => showSendError(null));
$("confirm").addEventListener("click", () => act(() => api("POST", "/api/transfer/confirm")));
$("cancel").addEventListener("click", () => act(() => api("POST", "/api/transfer/cancel")));
$("crash").addEventListener("click", () => act(() => api("POST", "/api/worker/crash")));
$("start").addEventListener("click", () => act(() => api("POST", "/api/worker/start")));
$("reset").addEventListener("click", () => act(() => api("POST", "/api/reset")));
$("bank-status").addEventListener("change", event =>
    act(() => api("PUT", "/api/accounts/Sam/status", { status: event.target.value })));

// ---- showing it ----

function render() {
    const { accounts, worker, transfer } = state.latest;
    const sweta = accounts.find(account => account.name === "Sweta");
    const sam = accounts.find(account => account.name === "Sam");
    const dead = worker === "crashed";
    const going = transfer !== null && !ENDINGS.includes(transfer.status);
    const missing = ALL_THE_MONEY - sweta.balance - sam.balance;
    if (!transfer) state.crashed = false;
    if (dead && going) state.crashed = true;

    document.body.classList.toggle("dead", dead);

    renderAccount("sweta", sweta);
    renderAccount("sam", sam);
    renderSwetasPhone(transfer, going, dead);
    renderBank(sam.status);
    renderApp(dead);
    renderMoney(transfer, missing);
    renderSteps(transfer, dead);

    const [headline, detail] = story(transfer, dead, missing);
    setText("headline", headline);
    setText("detail", detail);
    $("headline").classList.toggle("alarm", dead && missing > 0);
    document.body.classList.add("ready"); // shows the page, now that the first answer is in place
}

function renderAccount(id, account) {
    const balance = $(`${id}-balance`);
    const text = dollars(account.balance);
    if (balance.textContent !== text) {
        balance.textContent = text;
        if (document.body.classList.contains("ready")) restart(balance, "changed");
    }

    // Newest first. Only redrawn when there's a new one, so the old ones don't slide in again.
    const list = $(`${id}-notifications`);
    if (list.dataset.count !== String(account.notifications.length)) {
        list.dataset.count = account.notifications.length;
        list.replaceChildren(...account.notifications.toReversed().slice(0, 3).map(message => {
            const item = document.createElement("li");
            item.textContent = message;
            return item;
        }));
    }
}

// Sweta's phone shows the form, then the question, then that it's being taken care of.
function renderSwetasPhone(transfer, going, dead) {
    const asking = going && transfer.status === "confirming";
    $("send-form").hidden = going;
    $("question").hidden = !asking;
    $("waiting").hidden = !going || asking;
    if (asking) setText("question-text", `You're about to send ${dollars(transfer.amount)} to ${transfer.to}.`);
    if (going && !asking) {
        setText("waiting-text", {
            cancelling: "You said no.",
            expiring: "Time's up.",
            refunding: `${dollars(transfer.amount)} is coming back to you.`,
        }[transfer.status] ?? `Sending ${dollars(transfer.amount)} to ${transfer.to}…`);
    }
    renderCountdown();
}

function renderCountdown() {
    const confirmBy = state.latest?.transfer?.confirmBy;
    if (!confirmBy) {
        setText("countdown", "");
        return;
    }
    const seconds = Math.max(0, Math.ceil((confirmBy - Date.now()) / 1000));
    setText("countdown", `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")} left to answer`);
}

function renderBank(status) {
    if (!state.busy) document.querySelector(`input[name=bank][value=${status}]`).checked = true;
    setText("bank-hint", {
        open: "Money can come in.",
        down: "The bank isn't answering. The app keeps trying.",
        closed: "The bank says no for good. The money goes back.",
    }[status]);
}

function renderApp(dead) {
    setText("app-status", dead ? "Crashed" : "Running");
    $("crash").hidden = dead;
    $("start").hidden = !dead;
}

// The money sits with the sender, in between, or with the receiver.
function renderMoney(transfer, missing) {
    const delivered = transfer && ["arrived", "notifying"].includes(transfer.status);
    $("track").dataset.at = missing > 0 ? "between" : delivered ? "receiver" : "sender";
    $("track").classList.toggle("empty", !transfer);
    setText("money", dollars(missing > 0 ? missing : transfer?.amount ?? 50));
}

// A line to say what's going on, and one to say why, or what to try next.
function story(transfer, dead, missing) {
    if (!transfer) {
        return dead
            ? ["The app is dead.", "You can still send money from Sweta's phone. Temporal keeps it for when the app is back."]
            : ["Send Sam some money.", "Then crash the app before it gets there."];
    }
    const { from, to, status, attempt, lastError } = transfer;
    const amount = dollars(transfer.amount);
    const again = state.crashed ? ", even though the app crashed on the way" : "";

    switch (status) {
        case "confirming": return dead
            ? ["The app is dead, but you can still answer.", "Temporal keeps your answer until the app is back."]
            : [`Waiting for ${from} to answer.`, "No money has moved yet."];
        case "cancelling": return ["Temporal has your no.", dead ? "The app will cancel it once it's started again." : "No money has moved."];
        case "expiring": return ["Nobody answered in time.", dead ? "The app will end it once it's started again." : "No money has moved."];
        case "withdrawing": return dead
            ? ["Temporal has your yes.", "The app will act on it once it's started again."]
            : [`Taking ${amount} from ${from}.`, retrying(attempt, lastError)];
        case "on-its-way": return dead
            ? [`${dollars(missing)} is missing.`, `It left ${from}'s account, ${to} doesn't have it, and the app that was moving it is dead.`]
            : [`${amount} is on its way.`, "It has left one account and isn't in the other yet. Crash the app now."];
        case "depositing": return dead
            ? [`${dollars(missing)} is missing.`, `It left ${from}'s account, ${to} doesn't have it, and the app that was moving it is dead.`]
            : [`Giving ${amount} to ${to}.`, retrying(attempt, lastError)];
        case "refunding": return dead
            ? [missing > 0 ? `${dollars(missing)} is missing.` : "The app is dead.", "The app was giving it back when it died. It will finish once it's started again."]
            : [`${to}'s bank said no.`, lastError ? retrying(attempt, lastError) : `Giving ${amount} back to ${from}.`];
        case "notifying": return [`${to} has the ${amount}.`, dead ? "The app will tell them both once it's started again." : "Telling them both."];

        case "arrived": return [`${to} got the ${amount}${again}.`, state.crashed
            ? "It picked up where it stopped, and nobody was charged twice."
            : `Send some more, and crash the app before it gets there.`];
        case "refunded": return [`${from} got the ${amount} back${again}.`, `${to}'s bank didn't take it, so nothing is lost.`];
        case "cancelled": return ["Cancelled.", "No money moved."];
        case "expired": return ["Nobody answered in time.", "It was cancelled, and no money moved."];
        case "not-enough-money": return [`${from} doesn't have ${amount}.`, "No money moved."];
        default: return ["The transfer stopped.", lastError ?? "Someone stopped it in Temporal. Start over to try again."];
    }
}

function retrying(attempt, lastError) {
    return lastError ? `${lastError}. Try ${attempt}…` : "";
}

// Works out which steps are done from how far the transfer got.
function renderSteps(transfer, dead) {
    const amount = dollars(transfer?.amount ?? 50);
    const from = transfer?.from ?? "Sweta";
    const to = transfer?.to ?? "Sam";
    const status = transfer?.status;
    const refund = ["refunding", "refunded"].includes(status);

    const steps = [
        "Ask “Is this you?”",
        `Take ${amount} from ${from}`,
        "Wait while it's on its way",
        `Give ${amount} to ${to}`,
        ...(refund ? [`Give ${amount} back to ${from}`] : ["Tell them both"]),
    ];
    // How many steps are done, and whether the one after them didn't work.
    const [done, problem] = {
        confirming: [0], cancelling: [0, "The answer was no"], cancelled: [0, "The answer was no"],
        expiring: [0, "No answer in time"], expired: [0, "No answer in time"],
        withdrawing: [1], "not-enough-money": [1, "Not enough money"],
        "on-its-way": [2], depositing: [3], refunding: [3, "The bank said no"], refunded: [3, "The bank said no"],
        notifying: [4], arrived: [5],
    }[status] ?? [0];
    const over = !transfer || ENDINGS.includes(status);

    const signature = JSON.stringify([steps, status, dead]);
    if ($("steps").dataset.shown === signature) return;
    $("steps").dataset.shown = signature;
    $("steps").replaceChildren(...steps.map((text, i) => {
        const item = document.createElement("li");
        item.textContent = text;
        if (i < done) item.className = "done";
        else if (i === done && problem) {
            item.className = "problem";
            const why = document.createElement("span");
            why.textContent = problem;
            item.append(why);
        } else if (refund && i === done + 1) item.className = status === "refunded" ? "done" : dead ? "stuck" : "now";
        else if (i === done && !over) item.className = dead ? "stuck" : "now";
        return item;
    }));
    $("temporal-link").hidden = !transfer;
}

function renderBusy() {
    for (const button of document.querySelectorAll("button")) button.disabled = state.busy;
}

function showError(message) {
    $("error").hidden = !message;
    setText("error", message ?? "");
}

function showSendError(message) {
    $("send-error").hidden = !message;
    setText("send-error", message ?? "");
}

// Only touches the page when the text is different, so screen readers don't read it again twice a second.
function setText(id, text) {
    if ($(id).textContent !== text) $(id).textContent = text;
}

function restart(element, animation) {
    element.classList.remove(animation);
    void element.offsetWidth; // makes the browser notice, so the animation plays again
    element.classList.add(animation);
}

function dollars(amount) {
    return "$" + amount.toLocaleString("en-US");
}

setInterval(renderCountdown, 250);
keepRefreshing();
