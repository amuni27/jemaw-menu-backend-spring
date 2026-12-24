-- AGF-S2-41: the guest menu palette a restaurant's owner published, by name only; the color values live in the website.
-- One optional row per restaurant: no row means Agafari Classic (today's look). Deleted with the restaurant. A separate
-- table, because saving the business profile rewrites the whole business row. Additive only: V1-V23.8 untouched.
create table business_menu_palette (
    business_id varchar(255)             not null,
    palette     varchar(32)              not null,
    row_version bigint                   not null default 0,
    updated_at  timestamp with time zone not null,
    updated_by  varchar(255)             not null,
    constraint pk_business_menu_palette primary key (business_id),
    constraint fk_business_menu_palette_business foreign key (business_id) references business (id) on delete cascade,
    constraint ck_business_menu_palette_name check (palette ~ '^[a-z]+(-[a-z]+)*$')
);
