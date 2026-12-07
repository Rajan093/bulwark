-- Headings are written the way customers ask, so a match in the heading counts for more than a match in the body.
ALTER TABLE policy_chunk DROP COLUMN tsv;
ALTER TABLE policy_chunk ADD COLUMN tsv TSVECTOR GENERATED ALWAYS AS
    (setweight(to_tsvector('english', heading), 'A') || setweight(to_tsvector('english', body), 'B')) STORED;
CREATE INDEX policy_chunk_tsv ON policy_chunk USING GIN (tsv);
