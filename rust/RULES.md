# RULES

Behavior the port must keep exactly (learned from the source and from reviews):

1. `Tab.toJson` writes keys in the order `id, name, url, emoji`, and writes `emoji` as `""` when
   there is none.
2. `Tab.fromJson` treats a missing or empty `emoji` as `null`, and fails on a missing `id`, `name`
   or `url`.
3. `normalizeUrl` passes `http://`/`https://` through unchanged; otherwise it looks at the first
   path segment only: `localhost*`, `127.0.0.1*`, or ASCII `^[0-9.]+(?::[0-9]+)?$` get `http://`,
   everything else gets `https://`.
4. Adding a tab trims name, URL and emoji, normalizes the URL, and rejects an empty name or URL
   and a URL that matches an existing tab.
5. Editing a tab normalizes the URL *before* the emptiness check (an empty URL field becomes
   `https://`), keeps the tab `id`, and reports whether the URL changed so the caller reloads.
6. Deleting refuses when one tab remains; when the deleted tab was active, the next active tab is
   the first remaining tab.
7. Moving a tab only happens when `index + direction` stays in range.
8. The initial tab is the last active id if it still exists, otherwise the first tab.
9. Data URL decoding takes the base64 payload after the first comma and ignores whitespace.

To add a rule: `rust-anything rules . --add "<rule>"` from the repository root.