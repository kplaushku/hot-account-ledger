# hot-account-ledger

A double-entry ledger service on PostgreSQL that does not queue every transfer behind the fee account.

Work in progress: this commit holds the build, the CI and an application that starts and reports its health.

    ./mvnw verify    # needs Java 21 or newer and a running Docker

MIT licence.
