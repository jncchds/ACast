# ACast compatibility log

One row per site tried. To fill a row: cast on the site, then run `await __ua_pp_chds_acast.report()` in DevTools on
that page (or copy the `[ACast] compat row` line from the console) and paste it here. Add what actually happened on the
TV in **TV result**.

**Check** is ACast's prediction of whether the TV can fetch the stream on its own:
- *TV can fetch it*: Tier 0 should work.
- *probably OK*: a plain file that ACast can't read cross-site; the TV doesn't need that, so it may still play.
- *CORS-locked*: only the site itself may read it, so it needs Tier 2.
- *needs cookies/Referer*: needs Tier 2.
- *(approx.)*: the page blocked the sandboxed check, so CORS was not really tested.

| Date | Site | Stream | Media host | Check | Cast outcome | TV result |
|---|---|---|---|---|---|---|
