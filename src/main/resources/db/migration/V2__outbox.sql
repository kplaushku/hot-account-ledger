-- transfers not yet accepted by the events endpoint
create table outbox (
    transfer_id bigint primary key references transfer
);
