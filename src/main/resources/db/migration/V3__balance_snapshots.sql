-- sum of all postings up to posting_id
create table balance_snapshot (
    account_id text collate "C" primary key references account,
    posting_id bigint not null,
    balance    bigint not null
);
