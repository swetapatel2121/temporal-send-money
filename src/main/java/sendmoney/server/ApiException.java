package sendmoney.server;

// Why a request didn't work, with the HTTP status to answer. The message is shown on the page.
class ApiException extends RuntimeException {
    final int status;

    ApiException(int status, String message) {
        super(message);
        this.status = status;
    }
}
