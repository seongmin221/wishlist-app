-- B10: purpose archive records with an immutable candidate snapshot.
-- A record lives only while its purpose is ARCHIVED; restoring or deleting it removes the record and its snapshot.
-- Pre-B11 work tables carry no production data yet, so plain transactional DDL is used.
create table archives (
    id uuid primary key,
    owner_id uuid not null references app_users(id),
    purpose_id uuid not null,
    title text not null check (char_length(title) between 1 and 40),
    purpose_name text not null check (char_length(purpose_name) between 1 and 40),
    purpose_description text check (char_length(purpose_description) <= 200),
    purpose_color_key varchar(16) not null check (purpose_color_key in ('CORAL','MUSTARD','PERIWINKLE','CYAN','MINT','PINK')),
    purpose_icon_key varchar(16) not null check (purpose_icon_key in ('HEART','HOME','PLANE','GIFT','TENT','MUSIC','STAR','BOOK')),
    purchased_item_id uuid,
    candidate_count integer not null check (candidate_count between 1 and 500),
    version integer not null default 1 check (version > 0),
    archived_at timestamptz not null default clock_timestamp(),
    updated_at timestamptz not null default clock_timestamp(),
    unique (owner_id, id),
    unique (purpose_id),
    foreign key (owner_id, purpose_id) references purposes(owner_id, id),
    foreign key (owner_id, purchased_item_id) references wishlist_items(owner_id, id)
);
create index archives_owner_recent_idx on archives (owner_id, archived_at desc, id desc);

-- Display values copied at archive time; reads never join live purposes or categories.
create table archive_items (
    archive_id uuid not null,
    owner_id uuid not null,
    position integer not null check (position >= 0),
    item_id uuid not null,
    purchased boolean not null,
    product_name text,
    product_brand text,
    product_price numeric(19,4),
    product_currency char(3),
    source_url text not null,
    product_image_url text,
    media_asset_id uuid,
    category_kind varchar(8) check (category_kind in ('PUBLIC','CUSTOM')),
    category_id varchar(128),
    category_name text,
    category_parent_id varchar(16),
    item_created_at timestamptz not null,
    primary key (archive_id, position),
    unique (archive_id, item_id),
    foreign key (owner_id, archive_id) references archives(owner_id, id) on delete cascade,
    foreign key (owner_id, item_id) references wishlist_items(owner_id, id),
    foreign key (owner_id, media_asset_id) references media_assets(owner_id, id),
    constraint archive_items_category_check check ((category_kind is null) = (category_id is null) and (category_id is null) = (category_name is null)),
    constraint archive_items_price_currency_check check ((product_price is null) = (product_currency is null))
);
create index archive_items_media_idx on archive_items (media_asset_id) where media_asset_id is not null;

-- ARC-02 and ARC-08 replay the body stored at success. No archive FK: the record may be gone by the time a resend arrives.
create table archive_receipts (
    owner_id uuid not null references app_users(id),
    operation varchar(32) not null check (operation in ('CREATE_ARCHIVE','RESTORE_ARCHIVE')),
    idempotency_key uuid not null,
    request_fingerprint char(64) not null check (request_fingerprint ~ '^[0-9a-f]{64}$'),
    archive_id uuid not null,
    result_json jsonb not null,
    created_at timestamptz not null default clock_timestamp(),
    primary key (owner_id, operation, idempotency_key)
);

-- ARC-09: one successful deletion per record; a resend with the same version replays 204. Kept for the account lifetime.
create table archive_deletion_receipts (
    owner_id uuid not null references app_users(id),
    archive_id uuid not null,
    expected_version integer not null check (expected_version > 0),
    created_at timestamptz not null default clock_timestamp(),
    primary key (owner_id, archive_id)
);
