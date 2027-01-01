package sendmoney.server;

// What the page shows about a transfer. ROADMAP.md lists the statuses.
// confirmBy is when the time to confirm runs out, or null if the clock hasn't started or doesn't matter anymore.
// attempt and lastError are about the bank call that's being made right now: how many times it's been tried,
// and why it didn't work the last time.
record Transfer(
        String from,
        String to,
        int amount,
        String status,
        Long confirmBy,
        int attempt,
        String lastError
) {}
