# ADR-0079: The feed shows stories about an actor; a mention stays on the actor's page

- **Status:** Accepted
- **Date:** 2026-10-18
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0039](0039-free-rule-based-role-classifier.md) (subject or mentioned), [ADR-0051](0051-latest-news-feed-and-trending.md) (the feed and trending), [ADR-0070](0070-news-actor-photos-and-trending-headlines.md) (why trending), [ADR-0074](0074-actors-by-their-description.md) (who is an actor)

## Context

Testing on real data (2026-10-18), 10 of the latest 50 stories in the feed were about
someone else: an actor was only named in the summary. "Donald Trump Finally Arrives On 'SNL
UK'…" was shown for James Austin Johnson, who plays Trump; a production designer's
interview for Josh Brolin. The feed put the wrong person in front of the story.

Two more things showed up:

- **People who left the index were still used.** About 9,800 people who aren't actors
  (ADR-0074) were still in the local index: the sync's 5% guard withheld their removal. And
  people who have left the index kept appearing in the feed, trending and related lists,
  with no name.
- **"Why trending" could be a mention:** an actor only mentioned in the period got that
  story as the reason.

## Decision

- **The feed (`/api/news`) shows a story only if one of its actors is its subject** (named
  in the headline). Mentions are kept, as ADR-0039 stores them: on the mentioned actor's own
  page (`/api/actors/{id}/news`, `role: mentioned`), and they still count 1 for trending (a
  subject counts 2). A page is filled up from the next rows when stories are left out.
- **Only people still in the index** are named, ranked or used to show a story, in the
  feed, trending and related lists. Their stored news is kept (ADR-0042), unseen. Until the
  search index is first built, nobody is held back.
- **"Why trending" is a story about the actor,** or none: the site then shows the actor's
  description, as it does without a headline.
- **The front end labels a mention** "Mentioned" on the actor's page.
- **Fresher:** feeds are polled every 5 minutes (was 15), the search index is rebuilt every
  5 minutes (was 15; a rebuild takes 10 to 14 seconds for ~74,000 actors), and trending and
  related actors are cached 5 minutes (was 10, ADR-0051). A removal still applies within 30
  seconds (ADR-0076).

## Consequences

### Positive

- Every story in the feed is about someone it shows.
- A person who left the index disappears from every list at once, not only from search.

### Negative

- **The feed is about a fifth shorter.** Mention-only stories are only on the actors' pages.
- **A page of the feed can read more rows** to fill up: at most 10 reads of a day's partition.

### Neutral

- Names in the feed, trending and related lists are no longer null in practice; the field
  stays nullable in the contract.
- An existing store with older people needs ADR-0074's one-off sync with
  `INDEX_MAXREMOVALPERCENT=15`; production starts empty.
