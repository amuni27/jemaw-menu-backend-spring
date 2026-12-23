-- AGF SUB-R5-07 (V23.8, PO S-D option a): verified refund settlement. Additive only:
--   * payment.refund_of_payment_id: a REFUND row names the verified CHARGE it refunds (same restaurant, provider, currency);
--   * the cumulative ceiling: the REFUND rows of one charge never exceed it (FIN-05, database side), checked under a lock on
--     the charge so concurrent settlements are checked one after another;
--   * the settlement guard: a refund request may be SUCCEEDED only with its matching verified REFUND row at commit.
-- No existing row changes. A database that already holds REFUND rows can't link them to a charge, so it is refused.

do $$
begin
    if exists (select 1 from payment where kind = 'REFUND') then
        raise exception 'V23.8 refused: REFUND ledger rows exist without a link to the charge they refund';
    end if;
end $$;

alter table payment add column refund_of_payment_id varchar(36);
alter table payment add constraint fk_payment_refund_of foreign key (refund_of_payment_id) references payment (id);
alter table payment add constraint ck_payment_refund_link check ((kind = 'REFUND') = (refund_of_payment_id is not null));
create index ix_payment_refund_of on payment (refund_of_payment_id) where refund_of_payment_id is not null;

create function payment_refund_guard() returns trigger language plpgsql as $$
declare
    charge   payment%rowtype;
    refunded bigint;
begin
    if new.refund_of_payment_id is null then return new; end if; -- ck_payment_refund_link refuses it
    -- the charge is locked first: two refunds of one charge are checked one after the other, each seeing the other's row
    select * into charge from payment where id = new.refund_of_payment_id for update;
    if not found or charge.kind <> 'CHARGE' or charge.status <> 'SUCCEEDED' or charge.verified_at is null then
        raise exception using errcode = '23514', message = 'a refund must refund a verified charge (payment_refund_guard)';
    end if;
    if charge.business_id <> new.business_id or charge.provider <> new.provider or charge.currency <> new.currency then
        raise exception using errcode = '23514', message = 'a refund must have its charge''s restaurant, provider and currency (payment_refund_guard)';
    end if;
    select coalesce(sum(amount_minor), 0) into refunded from payment where refund_of_payment_id = charge.id and kind = 'REFUND' and status <> 'FAILED';
    if new.status <> 'FAILED' and refunded + new.amount_minor > charge.amount_minor then
        raise exception using errcode = '23514', message = 'refunds can''t exceed the charge (payment_refund_ceiling)';
    end if;
    return new;
end $$;

create trigger payment_refund_guard before insert on payment
    for each row when (new.kind = 'REFUND') execute function payment_refund_guard();

-- Reads the request as it stands at commit, so the status and its REFUND row may be written in either order.
create function refund_request_settled_evidence() returns trigger language plpgsql as $$
begin
    if not exists (select 1 from refund_request r
                   join payment p on p.refund_of_payment_id = r.payment_id and p.provider_payment_ref = r.provider_refund_ref
                   where r.id = new.id and r.status = 'SUCCEEDED' and p.kind = 'REFUND' and p.status = 'SUCCEEDED'
                     and p.verified_at is not null and p.amount_minor = r.amount_minor) then
        raise exception using errcode = '23514', message = 'a succeeded refund needs its verified REFUND ledger row (refund_request_settled_evidence)';
    end if;
    return null;
end $$;

create constraint trigger refund_request_settled_evidence after insert or update on refund_request
    deferrable initially deferred
    for each row when (new.status = 'SUCCEEDED') execute function refund_request_settled_evidence();
