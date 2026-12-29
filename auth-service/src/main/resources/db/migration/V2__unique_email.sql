-- Login identifies a user by email alone, so an email must belong to one account.
-- Before this, registering a second tenant with someone's email broke their login.
--
-- This fails on purpose if two accounts already share an email: which one keeps it
-- is a decision for a person, not a migration.
UPDATE auth.users SET email = lower(email) WHERE email <> lower(email);

DROP INDEX IF EXISTS auth.idx_users_email;
CREATE UNIQUE INDEX uq_users_email ON auth.users (lower(email));
