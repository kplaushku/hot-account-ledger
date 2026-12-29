-- sum of all postings up to posting_id
create table balance_snapshot (
    account_id text collate "C" primary key references account,
    posting_id bigint not null,
    balance    bigint not null
);

create index account_without_floor on account (id) where min_balance is null;
