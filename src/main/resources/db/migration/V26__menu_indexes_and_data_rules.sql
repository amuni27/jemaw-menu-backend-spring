-- AGF-S2-64: indexes for the guest menu and the audit log, and data rules the application already follows. Additive only:
-- no table, column or row changes, V1-V25 untouched. A database that breaks a rule stops here with nothing changed; its
-- rows are examined by a person, never repaired by this file.

-- Menus, categories and dishes of one restaurant (every guest visit)
create index ix_menu_business on menu (business_id);
create index ix_category_menu on category (menu_id, sort_order);
create index ix_menu_item_category on menu_item (category_id, sort_order);
create index ix_menu_item_menu on menu_item (menu_id);

-- One row per restaurant and day; also the index for reading a restaurant's hours
alter table business_hours add constraint uk_business_hours_business_day unique (business_id, day_of_week);

-- What happened to one item, newest first (the log's rows stay append-only)
create index ix_admin_audit_event_target on admin_audit_event (target_id, action, occurred_at desc);

alter table menu_item add constraint ck_menu_item_price check (price >= 0);

alter table scheduled_change add constraint fk_scheduled_change_target_price foreign key (target_price_id) references plan_price (id);

-- Checked at commit: a replaced subscription is saved with its successor's id before the successor exists
alter table business_subscription add constraint fk_business_subscription_replaced_by foreign key (replaced_by_id)
    references business_subscription (id) deferrable initially deferred;
