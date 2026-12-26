-- AGF-S2-62: whether owners can choose menu colors, turned on or off by a Super Admin for all restaurants. At most one row;
-- no row means off. It counts only where the server setting app.menu-palettes-enabled releases the feature. Saved choices
-- (business_menu_palette) are never touched. Additive only: V1-V24 untouched.
create table menu_colors_switch (
    id          integer                  not null,
    enabled     boolean                  not null,
    row_version bigint                   not null default 0,
    updated_at  timestamp with time zone not null,
    updated_by  varchar(255)             not null,
    constraint pk_menu_colors_switch primary key (id),
    constraint ck_menu_colors_switch_single check (id = 1)
);
