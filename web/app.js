// The Send Money page. Twice a second it asks the server for the two accounts and whether the app is running, and
// works out the rest from the balances. Nothing here needs the app, so the page keeps working after a crash.

const REFRESH_MS = 500;
// Both accounts together. When there's less, the rest is in between: taken from one and not yet given to the other.
const ALL_THE_MONEY = 1000;

let latest = null;    // the server's last answer
let transfer = null;  // the transfer you started last: see "send-form" below
let problem = null;   // why the last button didn't work

const $ = id => document.getElementById(id);
const dollars = amount => "$" + amount.toLocaleString("en-US");
const person = name => latest.accounts.find(account => account.name === name);

// ---- talking to the server ----

async function api(method, path, body) {
    const response = await fetch(path, { method, body: body && JSON.stringify(body) })
        .catch(() => { throw new Error("The server isn't running. Start it with: make server"); });
    const text = await response.text();
    if (!response.ok) throw new Error(text);
    return text ? JSON.parse(text) : null;
}

async function refresh() {
    try {
        latest = await api("GET", "/api/state");
        show("error", problem);
        render();
    } catch (error) {
        show("error", error.message);
    }
}

async function keepRefreshing() {
    await refresh();
    setTimeout(keepRefreshing, REFRESH_MS);
}

// Runs what a button does, then shows the result right away. The buttons wait meanwhile.
async function act(action) {
    const buttons = document.querySelectorAll("button");
    buttons.forEach(button => button.disabled = true);
    problem = null;
    try {
        await action();
    } catch (error) {
        problem = error.message;
    }
    await refresh();
    buttons.forEach(button => button.disabled = false);
}

// ---- what the buttons do ----

$("send-form").addEventListener("submit", event => {
    event.preventDefault();
    const text = $("amount").value.trim();
    const amount = Number(text);
    if (!/^[1-9]\d*$/.test(text)) return show("send-error", "Enter whole dollars, like 50");
    if (amount > person("Sweta").balance) return show("send-error", `Sweta only has ${dollars(person("Sweta").balance)}`);

    act(async () => {
        await api("POST", "/api/transfer", { from: "Sweta", to: "Sam", amount });
        transfer = {
            amount,
            answer: null,     // then "yes" or "no"
            crashed: false,   // whether the app crashed on the way
            samHad: person("Sam").balance,
            swetasNotifications: person("Sweta").notifications.length,
        };
    });
});
$("amount").addEventListener("input", () => show("send-error", null));

function answer(yesOrNo, path) {
    act(async () => {
        try {
            await api("POST", path);
            transfer.answer = yesOrNo;
        } catch (error) {
            transfer = null; // the 2 minutes are over
            throw error;
        }
    });
}
$("confirm").addEventListener("click", () => answer("yes", "/api/transfer/confirm"));
$("cancel").addEventListener("click", () => answer("no", "/api/transfer/cancel"));

$("crash").addEventListener("click", () => act(() => api("POST", "/api/worker/crash")));
$("start").addEventListener("click", () => act(() => api("POST", "/api/worker/start")));
$("bank-status").addEventListener("change", event =>
    act(() => api("PUT", "/api/accounts/Sam/status", { status: event.target.value })));
$("reset").addEventListener("click", () => act(async () => {
    await api("POST", "/api/reset");
    transfer = null;
}));

// ---- showing it ----

// Where the money is.
function stage() {
    if (person("Sweta").balance + person("Sam").balance < ALL_THE_MONEY) return "between";
    if (!transfer) return "nothing";
    if (!transfer.answer) return "asking";
    if (transfer.answer === "no") return "cancelled";
    if (person("Sam").balance > transfer.samHad) return "arrived";
    if (person("Sweta").notifications.length > transfer.swetasNotifications) return "refunded";
    return "confirmed"; // but not taken from the account yet
}

function render() {
    const now = stage();
    const dead = !latest.workerRunning;
    const missing = ALL_THE_MONEY - person("Sweta").balance - person("Sam").balance;
    const amount = dollars(missing || transfer?.amount || 50);
    if (transfer && dead && ["asking", "confirmed", "between"].includes(now)) transfer.crashed = true;

    renderAccount("sweta", person("Sweta"));
    renderAccount("sam", person("Sam"));

    // Sweta's phone shows the form, then the question, then that the money is being sent.
    const sending = now === "confirmed" || now === "between";
    $("send-form").hidden = now === "asking" || sending;
    $("question").hidden = now !== "asking";
    show("question-text", `You're about to send ${amount} to Sam.`);
    show("waiting", sending ? `Sending ${amount} to Sam…` : null);

    const bank = person("Sam").status;
    document.querySelector(`input[name=bank][value=${bank}]`).checked = true;
    show("bank-hint", {
        open: "Money can come in.",
        down: "The bank isn't answering. The app keeps trying.",
        closed: "The bank says no for good. The money goes back.",
    }[bank]);

    document.body.classList.toggle("dead", dead);
    show("app-status", dead ? "Crashed" : "Running");
    $("crash").hidden = dead;
    $("start").hidden = !dead;

    $("track").dataset.at = now;
    $("money").textContent = amount;
    $("notes").hidden = now === "nothing";

    const [headline, detail] = story(now, dead, amount, bank);
    show("headline", headline);
    show("detail", detail);
    document.body.classList.add("ready"); // shows the page, now that the first answer is in place
}

// A line to say what's going on, and one to say why, or what to try next.
function story(now, dead, amount, bank) {
    const anyway = transfer?.crashed ? ", even though the app crashed on the way" : "";
    switch (now) {
        case "nothing": return dead
            ? ["The app is dead.", "You can still send money. Temporal keeps it for when the app is back."]
            : ["Send Sam some money.", "Then crash the app before it gets there."];
        case "asking": return dead
            ? ["The app is dead, but you can still answer.", "Temporal keeps your answer until the app is back."]
            : ["Waiting for Sweta to answer.", "No money has moved yet."];
        case "cancelled": return dead
            ? ["Temporal has your no.", "The app will cancel it once it's started again."]
            : ["Cancelled.", "No money moved."];
        case "confirmed": return dead
            ? ["Temporal has your yes.", "The app will act on it once it's started again."]
            : [`Taking ${amount} from Sweta.`, ""];
        case "between": return dead
            ? [`${amount} is missing.`, "It left Sweta's account, Sam doesn't have it, and the app that was moving it is dead."]
            : [`${amount} is on its way.`, bank === "down"
                ? "Sam's bank is down. The app keeps trying until it's back."
                : "It has left one account and isn't in the other yet. Crash the app now."];
        case "arrived": return [`Sam got the ${amount}${anyway}.`, transfer.crashed
            ? "It picked up where it stopped, and nobody was charged twice."
            : "Send some more, and crash the app before it gets there."];
        case "refunded": return [`Sweta got the ${amount} back${anyway}.`, "Sam's bank didn't take it, so nothing is lost."];
    }
}

function renderAccount(id, account) {
    show(`${id}-balance`, dollars(account.balance));

    // Newest first. Only redrawn when there's a new one, so the old ones don't slide in again.
    const list = $(`${id}-notifications`);
    if (list.dataset.count === String(account.notifications.length)) return;
    list.dataset.count = account.notifications.length;
    list.replaceChildren(...account.notifications.toReversed().slice(0, 3).map(message => {
        const item = document.createElement("li");
        item.textContent = message;
        return item;
    }));
}

// Shows a text, or hides it if there's none. Leaves it alone if it's the same, so screen readers don't repeat it.
function show(id, text) {
    $(id).hidden = text === null;
    if (text !== null && $(id).textContent !== text) $(id).textContent = text;
}

keepRefreshing();
