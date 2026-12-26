-- AGF-S2-67: history of important owner changes (sign-in security, prices, publishing, deletes). Additive only: one new
-- table, V1-V26 untouched. No foreign key, so an entry outlives the item it describes. Never passwords, tokens, full email
-- addresses, phone numbers or IP addresses.
create table owner_activity_event (
    id            varchar(36)  not null,
    occurred_at   timestamp(6) with time zone not null,
    business_id   varchar(255) not null,
    actor_user_id varchar(255) not null,
    actor_label   varchar(255) not null,
    action        varchar(64)  not null,
    target_type   varchar(64),
    target_id     varchar(255),
    target_name   varchar(255),
    old_value     varchar(255),
    new_value     varchar(255),
    constraint pk_owner_activity_event primary key (id)
);
create index ix_owner_activity_event_business on owner_activity_event (business_id, occurred_at desc);
create index ix_owner_activity_event_occurred_at on owner_activity_event (occurred_at);

-- Entries are never edited, and only entries older than 12 months can be deleted (OwnerActivityCleanup does it daily)
create function owner_activity_event_keep() returns trigger language plpgsql as $$
begin
    if tg_op = 'UPDATE' then
        raise exception 'owner_activity_event entries can''t be changed';
    end if;
    if old.occurred_at >= now() - interval '12 months' then
        raise exception 'owner_activity_event entries are kept for 12 months';
    end if;
    return old;
end
$$;

create trigger owner_activity_event_no_change before update or delete on owner_activity_event
    for each row execute function owner_activity_event_keep();
