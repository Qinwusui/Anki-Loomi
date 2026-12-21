-- The sealed habit ledger now includes coupon debits. Legacy binaries must
-- refuse this format rather than dropping unknown fields on their next write.
PRAGMA user_version=35;
