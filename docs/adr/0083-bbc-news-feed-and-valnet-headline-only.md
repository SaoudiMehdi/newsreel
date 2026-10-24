# ADR-0083: BBC News as a source, and Collider and Screen Rant headline-only

- **Status:** Accepted
- **Date:** 2026-10-25
- **Deciders:** Mehdi SAOUDI
- **Supersedes:** —
- **Related:** [ADR-0033](0033-news-first-rss-ingestion.md) (the feeds), [ADR-0075](0075-removals-and-publishers-text.md) (headline-only sources), [ADR-0081](0081-legal-review-fixes.md) (publishers' terms)

## Context

The site gets about 85 articles every 6 hours from six feeds. That is the publishers' output:
each feed holds its latest 10 to 12 items and is read every 5 minutes, so nothing is missed.
More news needs more sources, and the rule is free sources only.

A licensing review (2026-10-25) found almost every entertainment publisher limits its feed
to personal, non-commercial use, or sells access through a paid gateway. The BBC is an
exception. Its feeds page (https://www.bbc.co.uk/news/10628494) says: "We encourage the use
of BBC News feeds as part of a website, however, we do require that the proper format and
attribution is used when BBC News content appears. The attribution text should read "BBC
News" or "bbc.co.uk/news" as appropriate. You may not use any BBC logo or other BBC
trademark." The same review found that Valnet's terms
(https://www.valnetinc.com/en/terms-of-use §7) say "Should you use an RSS feed in any part
whatsoever, you shall not modify it in any way", while Newsreel cuts Collider's and Screen
Rant's summaries to 240 characters.

## Decision

- **BBC News Entertainment & Arts is a feed**
  (`https://feeds.bbci.co.uk/news/entertainment_and_arts/rss.xml`, about 25 items a week).
  Its stories are shown under `bbc.co.uk/news`, the credit the BBC asks for, not under the
  feed's host: `FeedPoller.sourceName` maps a host to a publisher's required credit. No BBC
  logo is ever shown. The BBC "reserve[s] the right to prevent the distribution": an
  objection is handled like any publisher's opt-out (`source bbc.co.uk/news`).
- **Collider and Screen Rant become headline-only by default**
  (`NEWS_HEADLINEONLYSOURCES`), until Valnet agrees in writing. They keep their volume: only
  the summary goes.
- **No paid sources.** Feeds whose terms need a licence or a payment (PMC through TollBit,
  People Inc, Bauer, Future, Hearst, Webedia) aren't added; permission can be asked for
  free.

## Consequences

- A few more stories a day, mostly British TV, music and film. Fewer name a Hollywood
  actor, so fewer are stored than are read.
- `source` is no longer always a host. Exclusions and `NEWS_HEADLINEONLYSOURCES` use the
  shown name (`bbc.co.uk/news`), which is what an operator sees on the site.
- Valnet's ban on crawling (§15) isn't resolved by headline-only: permission should still
  be asked.
