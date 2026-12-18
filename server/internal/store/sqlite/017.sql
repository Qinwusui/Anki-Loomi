-- Account IDs, currency, ownership and balances stay in finance_accounts.
CREATE TABLE finance_assets(
 account TEXT NOT NULL REFERENCES finance_accounts(id) ON DELETE CASCADE,
 revision INTEGER NOT NULL,
 entry TEXT NOT NULL,
 PRIMARY KEY(account,revision)
);
PRAGMA user_version=17;
