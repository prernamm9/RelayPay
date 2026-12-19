create table if not exists wallets (
 id varchar(36) primary key, public_key text not null, balance bigint not null default 0,
 check (id='reserve' or balance >= 0)
);
insert into wallets(id, public_key) select 'reserve','' where not exists (select 1 from wallets where id='reserve');
create table if not exists payments (
 id varchar(36) primary key, payer varchar(36) references wallets, recipient varchar(36) references wallets,
 amount bigint not null check (amount>0), created bigint not null, settled bigint not null,
 original_id varchar(36) unique references payments, proof text not null, check (payer <> recipient)
);
create index if not exists payer_time on payments(payer, settled);
create index if not exists recipient_time on payments(recipient, settled);
create table if not exists entries (
 payment varchar(36) references payments, wallet varchar(36) references wallets,
 delta bigint not null, primary key(payment,wallet)
);
create table if not exists outbox (
 payment varchar(36) primary key references payments, attempts int default 0 not null,
 due bigint default 0 not null, published boolean default false not null
);
