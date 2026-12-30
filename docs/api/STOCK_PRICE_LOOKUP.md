# Stock price lookup

`POST /admin/stock/prices` reads the configured price warehouse; it does not
modify Folio. The request contains Woo `skus` and a `priceMap` from Woo role to
Folio price name. Retail comes from `SCL_ARTC.CENA_ARTIC`; role prices come
from `SCL_PRIC` (RUB_PRICE, falling back to VALT_PRICE only when null).

Leading and trailing spaces do not affect either SKU lookup. Interior spaces
remain significant. Retail retains its existing en-dash to hyphen lookup.
Each response item echoes the original requested SKU in request order.
Missing retail or a missing mapped role price is null, never an inferred zero.
Consumers must preserve the corresponding saved price on missing data and
accept an explicit numeric zero. Deploy the Woo consumer guard before Java.

## Availability keys (not prices)

`POST /admin/stock/stock/query` and the stock lookup in `/admin/stock/stock/movements`
match on SKU without leading or trailing ASCII spaces (U+0020). No case folding,
internal whitespace, NBSP or punctuation replacement. Query each distinct key once
before chunking; return the original request spelling and order, including repeat
occurrences. Keep locations separate. The SQL aggregate retains distinct raw
spellings so ambiguous rows cannot silently add to stock or turn into zero.
An empty key, different requested spellings for one key, an unexpected SQL key,
duplicate location ID or multiple aggregates per location/key aborts the response.
Do not apply a failed batch as zero stock. Price rules and stored SKUs are unchanged.


## Ambiguous stock groups

POST /admin/stock/stock/query returns HTTP 409 with code STOCK_SKU_AMBIGUOUS
and indexes (unique zero-based input positions, including repeated occurrences)
when a warehouse group produces multiple rows for one key. No quantities are returned.
Never sum these rows or infer zero. A checkpointed full pull may exclude exactly
those positions, re-query the remainder once, and flag the run incomplete until
the disputed records have been reviewed. Other errors still reject the whole page.
