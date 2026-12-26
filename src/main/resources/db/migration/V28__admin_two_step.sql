-- AGF-S2-69: two-step sign-in for Super Admins. Additive only: two new tables, V1-V27 untouched. The authenticator key is
-- encrypted by the application and backup codes are stored as keyed hashes; neither is readable here.
create table admin_two_step (
    user_id           varchar(255) not null,
    secret_encrypted  varchar(255),
    set_up_at         timestamp(6) with time zone,
    last_used_step    bigint       not null,
    reset_done        boolean      not null,
    constraint pk_admin_two_step primary key (user_id),
    constraint fk_admin_two_step_user foreign key (user_id) references users (id) on delete cascade,
    constraint ck_admin_two_step_set_up check ((secret_encrypted is null) = (set_up_at is null))
);

create table admin_backup_code (
    id         varchar(36)  not null,
    user_id    varchar(255) not null,
    code_hash  varchar(64)  not null,
    used_at    timestamp(6) with time zone,
    constraint pk_admin_backup_code primary key (id),
    constraint uk_admin_backup_code unique (user_id, code_hash),
    constraint fk_admin_backup_code_user foreign key (user_id) references users (id) on delete cascade
);
