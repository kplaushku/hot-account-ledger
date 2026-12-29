-- min_balance set: balance is stored, every transfer locks the row
-- min_balance null: balance is derived from the postings
create table account (
    id          text collate "C" primary key check (id ~ '^[a-z0-9][a-z0-9:._-]{0,63}$'),
    currency    text not null check (currency ~ '^[A-Z]{3}$'),
    min_balance bigint,
    balance     bigint,
    created_at  timestamptz not null default now(),
    check ((min_balance is null) = (balance is null)),
    constraint balance_not_below_floor check (balance >= min_balance)
);

-- one row per idempotency key, refused transfers included
create table transfer (
    id              bigint generated always as identity primary key,
    idempotency_key text collate "C" not null unique,
    request_hash    bytea not null,
    posting_count   int not null,
    refusal_reason  text,
    refusal_message text,
    -- not now(): a transaction can wait for locks
    created_at      timestamptz not null default clock_timestamp(),
    check ((refusal_reason is null) = (refusal_message is null)),
    check (case when refusal_reason is null then posting_count >= 2 else posting_count = 0 end)
);

create table posting (
    id          bigint generated always as identity primary key,
    transfer_id bigint not null references transfer,
    account_id  text collate "C" not null references account,
    amount      bigint not null check (amount <> 0)
);
create index on posting (transfer_id);
create index on posting (account_id, id);

-- deferred: runs at commit, when all postings are in place
create function check_transfer() returns trigger language plpgsql as $$
declare
    checked_id bigint;
    expected   int;
    actual     record;
begin
    if tg_table_name = 'transfer' then
        checked_id := new.id;
    else
        checked_id := new.transfer_id;
    end if;
    select posting_count into expected from transfer where id = checked_id;
    select count(*) as postings, coalesce(sum(p.amount), 0) as total, count(distinct a.currency) as currencies
      into actual
      from posting p join account a on a.id = p.account_id
     where p.transfer_id = checked_id;
    if actual.postings <> expected or actual.total <> 0 or actual.currencies > 1 then
        raise exception 'transfer % does not balance: % of % postings, % currencies, sum %',
            checked_id, actual.postings, expected, actual.currencies, actual.total
            using errcode = 'check_violation';
    end if;
    return null;
end $$;

create constraint trigger transfer_balances after insert on transfer
    deferrable initially deferred for each row execute function check_transfer();
create constraint trigger transfer_balances after insert on posting
    deferrable initially deferred for each row execute function check_transfer();

create function reject_change() returns trigger language plpgsql as $$
begin
    raise exception '% on % is not allowed', tg_op, tg_table_name
        using errcode = 'restrict_violation', hint = tg_argv[0];
end $$;

create trigger append_only before update or delete or truncate on transfer
    for each statement execute function reject_change('Correct a mistake with a new transfer in the other direction.');
create trigger append_only before update or delete or truncate on posting
    for each statement execute function reject_change('Correct a mistake with a new transfer in the other direction.');
create trigger definition_is_final before update of id, currency, min_balance or delete or truncate on account
    for each statement execute function reject_change('Open a new account and move the balance with a transfer.');
