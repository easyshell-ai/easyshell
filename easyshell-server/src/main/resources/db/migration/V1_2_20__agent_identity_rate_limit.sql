-- Fixed hash buckets bound storage independently of untrusted identities or peer addresses.
CREATE TABLE agent_identity_rate_limit (
    bucket_id INT PRIMARY KEY,
    window_start TIMESTAMP(6) NOT NULL,
    attempts INT NOT NULL
);
