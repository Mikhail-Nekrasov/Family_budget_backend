ALTER TABLE users ADD COLUMN verified_email VARCHAR(254);
ALTER TABLE users ADD CONSTRAINT users_verified_email_unique UNIQUE (verified_email);

CREATE TABLE email_registration_code (
    email VARCHAR(254) PRIMARY KEY,
    challenge_id UUID NOT NULL,
    code_hash VARCHAR(64) NOT NULL,
    issued_at TIMESTAMP WITH TIME ZONE NOT NULL,
    attempts INTEGER NOT NULL
);
