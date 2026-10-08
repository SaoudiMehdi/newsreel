# ADR-0057: The index, not the ADR file, holds each record's current status

- **Status:** Accepted
- **Date:** 2026-10-08
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0001](0001-record-architecture-decisions.md) (amends it), [`docs/adr/README.md`](README.md) (the index)

## Context

ADR-0001 says a superseded record "keeps its text and gains a `Superseded by ADR-NNNN`
status", and step 5 of the index's "Writing a new one" says to set the old record's
status. The project has followed a stricter rule since: **an ADR file is never edited
once written**. Newer records say so ("0020 not edited", "0051 not edited").

The two rules contradict each other, and the architecture review before going public found
the result:

- **Files contradict the system.** 0006, 0007 and 0010 (Spark 1.6) still say "Status:
  Accepted" in their headers, and 0020 to 0024, 0030, 0032 and 0033 still say "Proposed
  — not implemented", although later records built all of them.
- **The index had drifted too.** It listed those eight built proposals under "Proposed —
  not implemented", and 0011, 0012, 0014, 0015 and 0016 as "Accepted" although the code
  they describe is gone. A newcomer reading the index would get the system backwards,
  and the index tells them not to read proposed records as a description of the system.

Editing the files again would break the immutability that makes the history trustworthy,
and the status of a record changes over time while its text shouldn't.

## Decision

- **The index (`docs/adr/README.md`) is the authoritative status of every record.** It
  says so at the top.
- **The status line inside an ADR file is its status on the day it was written**, and is
  never updated. Nothing else in the file is edited either.
- **A new status, "Implemented by ADR-NNNN"**, is for a proposal that a later record
  carried out, usually with changes. It tells the reader which record describes what was
  built. "Superseded by" now also covers a proposal dropped in favour of another.
- **When a new record replaces, implements or amends an old one**, the new record says
  so, and the old record's **row in the index** is updated. Step 5 of "Writing a new
  one" now says exactly this.
- The index was corrected under this rule:
  - 0011 and 0012 are superseded by 0037;
  - 0014 and 0015 by 0033 (implemented by 0036);
  - 0016 by 0024 (implemented by 0031);
  - 0017 by 0026;
  - 0020 to 0024, 0030, 0032 and 0033 are each "Implemented by" the record that built them;
  - 0027 and 0028 are superseded, never implemented;
  - the stale "not yet run end-to-end" notes are gone.

  0019 and 0038 remain the only open proposals.

## Consequences

### Positive

- One place tells the truth about every record, and it can be kept current without
  touching the history.
- ADR files stay exactly as written, so they can be trusted as a record of what was
  decided and why, at the time.

### Negative

- **A reader who opens an ADR file directly** (from search, or a link) sees its original
  status, which may be out of date. The index's note, and the convention that newer
  records name what they replace, are the mitigation.
- The index has to be updated with every new record. Step 5 makes that explicit.

### Neutral

- The template keeps its status choices, which are the statuses a record can have on the
  day it's written.

## Alternatives considered

- **Update the status line in old files only**, and nothing else: it's what ADR-0001
  says, and common practice. But it's still an edit, it has already been skipped many
  times here, and a forgotten update leaves a file that contradicts the index anyway.
- **A "superseded" banner added to old files**: the same edit by another name.
- **Move superseded records to an archive folder**: it breaks every link to them,
  including those in other records.

## Verification

- Every ADR file has exactly one row in the index, and every row links to an existing
  file (checked by script).
- Each changed status was checked against the record that replaces or implements it:
  - its "Supersedes" or "Implements" header (0026, 0043, 0044, 0045, 0048);
  - ADR-0037's note that 0011, 0012 and 0027 describe removed code;
  - the code: the parent `pom.xml`, the absence of Spark, imdb8 and the CSV tier.
