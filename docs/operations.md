# Operations

## Accepting changed bytes for an immutable coordinate

The log names the repository, path, recorded digest and offered digest. Confirm
with the publisher, through a channel other than this upstream, that the file was
replaced deliberately. Then run the following, with each digest as its 64 hex
digits, without the `sha256:` prefix, and expect `UPDATE 1`:

```sql
UPDATE first_use SET sha256 = '<offered>', note = '<date, who, why, previous digest>'
WHERE repository = '<repository>' AND path = '<path>' AND sha256 = '<recorded>';
```

Do not delete the row: that trusts whatever arrives next.
