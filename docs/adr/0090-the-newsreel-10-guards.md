# ADR-0090: The Newsreel 10's guards: per publisher, repeats, sensitive stories

- **Status:** Accepted
- **Date:** 2026-11-02
- **Deciders:** Mehdi SAOUDI
- **Related:** [ADR-0055](0055-trending-favours-recent-and-unusual-news.md) (the score), [ADR-0081](0081-legal-review-fixes.md) (sensitive stories), [ADR-0089](0089-the-newsreel-10-archive.md) (the archive)

## Context

The ranking analyst replayed the score on the stories of 26 October to 2 November 2026:

- **One publisher could carry an actor.** Quentin Tarantino was 4th on 6 stories, all from one
  site; Sydney Sweeney 7th with 5 of 6 from another. Two list-heavy sites wrote 42% of all
  stories.
- **A trial put a person forward.** Russell Brand was 2nd on 16 stories, all about his rape
  trial. ADR-0081 kept sensitive stories out of the "why" line but let them count, and four of
  them ("…, court hears", "Defense Lawyer Says…") weren't even detected as sensitive.
- **Repeats counted twice:** the same headline posted twice by one publisher.

## Decision

- **Sensitive stories don't count towards a rank** (crime, health, private life, as
  `SensitiveTopic` detects them). They stay on the actor's page and in the news, without a
  face, as before.
- **`SensitiveTopic` detects court reports:** "court hears", "court told", testify,
  prosecution, jurors, "jury heard/found…", acquittal, barrister, closing arguments, "'s
  defence", "defence lawyer/argues…", "rapes". A festival "jury" alone is not sensitive.
- **A publisher's repeat counts once:** the same headline (ignoring case and spaces) from the
  same publisher on the same day.
- **At most 2 stories per publisher count for one actor** in a window: the two heaviest (the
  newest, and a story about them before a mention).
- The baseline (an actor's usual coverage) leaves out sensitive stories and repeats too.
- These apply to `/api/trending` and to the weekly archive alike, since both use `score()`.

The counts shown next to an actor (`about`, `mentions`, `daily`) are now the counted stories.
