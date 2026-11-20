ALTER TABLE users ADD COLUMN qq_number varchar(11)
    CHECK (qq_number ~ '^[1-9][0-9]{4,10}$');
