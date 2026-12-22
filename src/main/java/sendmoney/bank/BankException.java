package sendmoney.bank;

// Why the bank refused, with the HTTP status to answer. 503 means "try again later". The others mean
// "this can never work", so there's no point in trying again.
class BankException extends RuntimeException {
    final int status;

    BankException(int status, String message) {
        super(message);
        this.status = status;
    }
}
