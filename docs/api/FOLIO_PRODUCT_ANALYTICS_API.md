# Product analytics schema v7

## Group branch conditions (2026-10-17)

Без изменения snapshot schema: capabilities включает
`features.groupHierarchy={supported:true,version:1,paths:[[level1,...,levelN],...]}`.
Пути DISTINCT из текущей проекции выбранных складов, 1–6 уровней, trailing empty
levels удалены; внутренний пустой уровень сохраняется как пустая строка.
Не строить дерево как декартово произведение level dictionaries.

`productFilters.groupBranches` — до 100 объектов `{"mode":"INCLUDE"|"EXCLUDE",
"path":["полный родитель","подгруппа",...]}`. На уровне строки текущего склада
каждый путь — AND точных равенств от уровня 1 до выбранного. Включённые пути
соединены OR, исключённые вычитаются через NOT(OR), независимо от порядка.
При отсутствии INCLUDE допустимы все строки за вычетом EXCLUDE. Исключение
предка выигрывает у включения потомка. COALESCE(...,'') сохраняет корректную
семантику исключений для незаполненных уровней. Все значения параметризованы.

Остальные фильтры, включая legacy groupLevel1–6, соединяются с ветками AND.
Старые DTO-конструкторы/запросы без веток сохраняют поведение. Неизвестный
корректный путь даёт пустую выборку, не сбрасывается. Неверный mode, пустой путь,
более 6 уровней, null/длина >255 символов и более 100 веток отвергаются.
Предикат применяется до totals, warehouse rows, ABC и paging. Нормализованные
ветки возвращаются в `appliedFilters.groupBranches` и участвуют в cursor scope.
WP проверяет feature version перед запросом и echo после ответа, чтобы старый
Java deploy не проигнорировал новый фильтр.

Тесты: `FolioGroupBranchesSqlTest`, `FolioProductAnalyticsServiceTest`.
Нужны деплои Java и WordPress; пересчёт снимков/миграция данных не требуются.

Обновлено: 2026-09-20.

В v6 исправлена семантика свободного остатка: `availableQuantity=REZ_KOLCH`,
`reservedQuantity=KON_KOLCH-REZ_KOLCH`. Нужны заново сформированные снимки
версии 7; query отвергает старые поколения, включая v6. Точный lifecycle:
[FOLIO_PRODUCT_SNAPSHOT_API.md](FOLIO_PRODUCT_SNAPSHOT_API.md#исправление-свободного-остатка-schema-6).
Формат availability из v5 сохранён.

Добавленное в v5: физическое наличие по дням, применимость MIN_TVRZAP и группы
складов. Точный контракт и инструкция фронту:
[FOLIO_PRODUCT_AVAILABILITY_FRONTEND_V5.md](FOLIO_PRODUCT_AVAILABILITY_FRONTEND_V5.md).
Остальные экономические формулы, включая `coverageDays`, не менялись.

API строит отчёты только по активным product snapshot в MariaDB. Запросы
`capabilities` и `query` не обращаются к ФОЛІО/MS SQL и ничего в ФОЛІО не
изменяют.

Проверено 2026-10-09: `productGroups` предварительно агрегирует каждую из шести
иерархий перед UNION ALL. Финальные код, MAX имени с fallback на код и сумма
количеств полностью сохраняют прежний контракт; повтор кода на нескольких
уровнях считается столько же раз. Это устраняет перенос большого сырого
справочника во временную таблицу перед каждым query, включая запрос одного SKU.
Production read-only сверка дала точное равенство всех1707 элементов/счётчиков;
ускоренный SELECT —5,8сек, старый combinedGroups превышал160сек HTTP timeout.
Это проверка SQL справочника, не production acceptance итогового прогноза.
Schema/индексы/снимки не изменяются; нужен deploy Java и новый API-запрос.

Также проверено 2026-10-09: агрегаты движений и средней стоимости запаса применяют
тот же отбор текущих карточек **до** агрегации истории. Соединение по базе, складу
и SKU сохраняет различия поставщика между складами; уникальный PK current не
размножает строки истории. Порядок current→history закреплён `STRAIGHT_JOIN`,
для движений используется существующий `idx_folio_product_movement_sku_date`:
без этого production planner выбирал просмотр warehouse PK и превышал timeout.
Read-only SQL итогов Pebeo за 09.02–08.10.2026 выполнился за 4,1сек.
Это измерение SQL, а не приёмка production прогноза. Регрессия MariaDB проверяет
складской отбор поставщика, даты/операции, среднемесячный запас, итоги и ABC basis.
API, экономические формулы и поколения снимков не меняются; нужен deploy Java.

## Внутренние резервы: schema 7

`rows[].internalTransferReservations` содержит `calculationVersion: 1`,
`status: CAPTURED`, `accounts: []`. Пустой массив означает подтверждённое отсутствие
подходящих счетов в выбранных снимках; отсутствующее поле — старый контракт, не ноль.
Элемент accounts: `sourceWarehouseId`, `generationId`, технический `documentId`,
видимый `documentNumber`, точное `sourceInfo` (SCL_NAKL.L_CP1_PLAT), `quantity`.
Строки одного SKU/склада/счёта суммируются. Поле не содержит клиентских данных.

Java классифицирует только строки текущих SCL_MOVE, где движение и шапка имеют
тип `С`, оба STND_UCHET=1, операция ровно `*ПЕРЕМЕЩЕНИЕ` (нормализация регистра
и краевых пробелов), VOZVRAT_PR=false, количество >0. Расходные/приходные документы,
неучитываемые и клиентские счета не включаются. Частичный остаток счёта берётся
из текущих строк; архив не читается. Для счетов нет ограничения горизонтом истории.
Выборка MariaDB не зависит от периода продаж или movementFilters: только selected
warehouses и SKU текущей страницы, generation ACTIVE/schema 7.

По уточнённому правилу владельца от 2026-09-20 потребитель прибавляет всю сумму
этих резервов к свободному остатку **sourceWarehouseId**, независимо от получателя.
Группа суммирует исправленные остатки своих складов. `sourceInfo` служит только
для показа документа: маршруты, распределение по получателям и дополнительное
подтверждение networkSnapshotConsistency для этой поправки не используются.
Клиентские резервы остаются вычтенными; regularSoldUnits/stockoutDemand не меняются.
Потребитель проверяет поколение того же склада и сумму internal <= physical−available.
Существующий отдельный контракт физического транзита не меняется. DTO и schema 7
совместимы с уточнённым правилом: повторная миграция или пересборка v7 не требуются.

## Подготовка данных

1. Применить Flyway migrations
   `V11__folio_product_analytics_schema_v3.sql` и
   `V12__folio_product_analytics_schema_v4.sql` и
   `V13__folio_product_availability_history.sql` и
   `V16__folio_internal_transfer_reservations.sql`.
2. После деплоя заново выполнить
   `POST /admin/folio/accounting-prices/snapshot/refresh` для каждого склада,
   который должен участвовать в аналитике.
3. Дождаться `status=ACTIVE`, `phase=COMPLETED` и
   `analyticsSchemaVersion=6`.

V12 использует `IF NOT EXISTS`, потому что MariaDB DDL не откатывается вместе
с Flyway-транзакцией во всех режимах. После прерванного старта migration может
успеть изменить current-таблицу, но не stage-таблицу. Повторный деплой должен
безопасно завершить недостающую часть. До успешного старта Java и регистрации
V12 в `flyway_schema_history` product snapshot не запускать.
Для v5 также требуется успешная V13; миграция сама не заполняет историю.

Активный snapshot старой схемы продолжает обслуживать старые экраны, но новый
`query` вернёт `ANALYTICS_SCHEMA_TOO_OLD`, пока выбранный склад не обновлён.
Ошибка нового refresh не удаляет прежнее активное поколение.

Если ФОЛИО недоступна при определении исходной базы или исполнитель отказал в постановке задачи в очередь, сервис возвращает ошибку, восстанавливает прежний статус и освобождает признак занятости. После устранения причины запрос можно повторить без перезапуска Java. Пока принятая задача выполняется, повторный запрос сохраняет защиту от одновременного запуска. Регрессионный тест — `failedSourceLookupAndRejectedSubmissionBothAllowRetryWithoutRestart`.

## Capabilities

```http
POST /admin/folio/product-analytics/capabilities
Content-Type: application/json
```

```json
{
  "sourceDatabase": "Paint_Ua",
  "warehouseIds": [1, 5, 7]
}
```

Ответ сообщает поколения выбранных складов, фактически поддержанные фильтры и
их справочники. Даты всегда являются ISO-строками `yyyy-MM-dd`, время —
`yyyy-MM-dd'T'HH:mm:ss.SSS`.

`purchasePolicy` отдельно сообщает готовность сетевой политики склада 7
«Киев ОПТ», его generation и порог неограниченного максимума `9999`.
`transit` сообщает готовность каждого настроенного транспортного источника,
generation, подтверждённые типы организаций поставщика `Т`/`I` и способ расчёта.
Склад 9 — только совместимый default при отсутствии `calculation.transit`.
Контракт выбора нескольких складов, revision и handoff:
[FOLIO_TRANSIT_WAREHOUSES_FRONTEND.md](FOLIO_TRANSIT_WAREHOUSES_FRONTEND.md).

Поддержаны:

- поиск по SKU/названию/основному GTIN и явный список SKU/GTIN;
- общая группа и уровни групп 1–6;
- отдел, тип товара, единица измерения;
- текущий поставщик карточки и состояние его назначения;
- вид операции, класс движения, режим спроса, тип документа;
- направление движения, условия оплаты, сегмент клиента;
- контрагент документа и тип организации;
- ABC и несколько складов.

Основной GTIN берётся из `SCL_ARTC.DOP3_ARTIC`. Дополнительные штрихкоды
`SCL_CODE` в schema v5 не входят.

Пока возвращаются `supported=false`, `reason=SOURCE_NOT_CONFIRMED`:

- бренд;
- менеджер продаж (`salesManagerCodes`), не поставщик;
- склад-источник и склад-получатель перемещения;
- SCM lead time и открытые заказы;
- XYZ.

Подневный stockout поддержан в v5 через `calculation.availability` — см.
[контракт наличия](FOLIO_PRODUCT_AVAILABILITY_FRONTEND_V5.md).

Frontend обязан скрывать или отключать неподдержанные поля. Он не должен
подменять их эвристикой.

## Query

```http
POST /admin/folio/product-analytics/query
Content-Type: application/json
```

```json
{
  "sourceDatabase": "Paint_Ua",
  "warehouseIds": [1, 5, 7],
  "period": {"from": "2025-09-01", "to": "2026-08-31"},
  "productFilters": {
    "search": "KR-84",
    "groups": {"mode": "EXCLUDE", "values": ["SERVICE"]},
    "currentSuppliers": {"mode": "INCLUDE", "values": ["KREUL"]},
    "supplierStates": {"mode": "INCLUDE", "values": ["CURRENT"]}
  },
  "movementFilters": {
    "movementClasses": {
      "mode": "EXCLUDE",
      "values": ["TRANSFER_IN", "TRANSFER_OUT"]
    },
    "demandModes": {"mode": "EXCLUDE", "values": ["ONE_OFF_ORDER"]}
  },
  "calculation": {
    "abcBasis": "GROSS_PROFIT",
    "includeReturns": true
  },
  "page": {"size": 50, "cursor": null},
  "sort": [{"field": "grossProfit", "direction": "DESC"}]
}
```

Для каждого справочного фильтра поддерживаются режимы:

- `ANY` — условие не применяется;
- `INCLUDE` — оставить указанные коды;
- `EXCLUDE` — исключить указанные коды.

Пустой `values` нормализуется в `ANY`. Значения надо брать из
`capabilities.dictionaries`, а не из видимого текста интерфейса.

### Product filters

`skus`, `groups`, `groupLevel1` … `groupLevel6`, `departments`,
`productTypes`, `units`, `currentSuppliers`, `supplierStates`, `barcodes`
используют объект `{mode, values}`. Поле `search` — строка до 200 символов.
Для `barcodes` значения валидируются непосредственно по активным снимкам и не
выгружаются огромным справочником в `capabilities.dictionaries`.

### Movement filters

`operationKinds`, `movementClasses`, `demandModes`, `documentTypes`,
`stockDirections`, `paymentTerms`, `customerSegments`, `counterparties`,
`organizationTypes` используют объект `{mode, values}`.

Фильтры движений меняют показатели периода, но не текущий остаток. Transfer не
классифицируется как продажа. `ONE_OFF_ORDER` сохраняется в фактических
финансовых показателях и отдельной one-off группе, но не входит в
`regularSoldUnits` и coverage.

### Calculation и сортировка

`abcBasis`: `REVENUE`, `GROSS_PROFIT` или `SOLD_UNITS`.

`serviceLevelPercent` и `demandHorizonDays` пока отклоняются кодом
`SOURCE_FIELD_NOT_CONFIRMED`: закупочный контур ещё не имеет подтверждённых
lead time и товара в пути.

Размер страницы: 1–500. Следующую страницу запрашивать с неизменными условиями
и `page.cursor=nextCursor` предыдущего ответа. В v5 курсор привязан к поколениям,
периоду, фильтрам, сортировке и определениям/ревизии групп. При смене любого
из этих входов — HTTP 409 `ANALYTICS_CURSOR_EXPIRED`: начать отчёт/экспорт заново,
не склеивать страницы разных снимков. Старые курсоры до v5 недействительны.

Сортировка: `sku`, `productName`, `physicalQuantity`, `inventoryValue`,
`soldUnits`, `salesRevenue`, `salesCogs`, `grossProfit`,
`averageInventoryValue`; направление `ASC` или `DESC`.

## Ответ query

- `context` — версия схемы, активное поколение и дата каждого склада, период;
- `appliedFilters` — нормализованные реально применённые условия;
- `totals` — итоги всей отфильтрованной совокупности, не только страницы;
- `rows` — агрегат SKU по выбранным складам;
- `rows[].warehouseBreakdown` — вклад каждого склада;
- `rows[].warehouseBreakdown[].orderPolicy` — интерпретация
  `MIN_TVRZAP/MAX_TVRZAP` конкретного склада;
- `rows[].networkOrderPolicy` — сетевое разрешение заказа по карточке склада 7
  «Киев ОПТ»;
- `rows[].dimensions.primaryBarcode` — основной GTIN карточки;
- `rows[].inTransitStock` — общий подтверждённый транзит и `sources[]` по отдельным транспортным складам;
- `rows[].abcClass` — A/B/C по выбранной базе;
- `facets` — справочники и counts выбранных активных snapshot;
- `nextCursor` — следующая страница или `null`;
- `warnings` — ограничения интерпретации;
- `errors` — пустой массив успешного отчёта.

Суммируемые показатели складываются по складам. Маржа, оборачиваемость, GMROI
и coverage пересчитываются из общих сумм. Текущий поставщик карточки в
`dimensions.currentSuppliers` и контрагент движения — разные сущности.

`includeReturns=true` показывает `returnQuantity` и `returnRevenue`, однако
return COGS пока не подтверждён. Поэтому `grossProfit` нельзя называть чистой
прибылью после возвратов; ответ содержит `RETURN_COGS_NOT_AVAILABLE`.

`facets` сейчас описывает выбранные склады до применения условий отчёта. Это
явно отмечено warning `FACETS_SCOPE_SELECTED_WAREHOUSES`.

## Товар в пути

`inTransitStock` строится только по опубликованным snapshot выбранных транспортных
складов (по умолчанию `[9]`) и не обращается к живой ФОЛІО во время отчёта.
В calculationVersion=3 физический запас сети включает внутренние перемещения:
источник `availableForNetworkPlanningQuantity = physicalQuantity - reservedQuantity`
не ограничен происхождением, но требует известных, неотрицательных и согласованных полей.
Поставщицкий `supplierInTransitAvailableQuantity` — отдельная часть этого запаса,
а не дополнительное слагаемое. Полный контракт и обязательная инструкция фронту:
[транспорт v3](FOLIO_TRANSIT_WAREHOUSES_FRONTEND.md).

Общий сетевой показатель дополнительно требует согласованности снимков продаж и
транспорта. У нынешних независимых v5-снимков доказательства общего среза нет:
`networkPlanningReady=false`, общий `availableForNetworkPlanningQuantity=null`,
`networkSnapshotConsistency.status=NETWORK_SNAPSHOT_CONSISTENCY_UNCONFIRMED`.
Простой refresh или одинаковая дата не исключает двойной учёт перемещённой партии.
Детали количества/поколений доступны; закупку автоматически не рекомендовать.
При пересечении областей — TRANSIT_SCOPE_OVERLAP; явный [] отключает учёт и даёт 0.

Следующие **supplierOriginStatus** — только отдельная диагностика происхождения,
они больше не определяют пригодность физического остатка источника для сети:

- `CONFIRMED_SUPPLIER_ORIGIN` — весь положительный входящий поток поставщицкий;
  `supplierInTransitAvailableQuantity=availableQuantity` на источнике;
- `NO_IN_TRANSIT_STOCK` — физический остаток равен 0, доступно 0;
- `NEGATIVE_TRANSIT_STOCK` — отрицательный остаток является ошибкой данных и
  не участвует в планировании;
- `OPENING_BALANCE_UNATTRIBUTED` — часть текущего остатка существовала до
  горизонта snapshot, происхождение не доказано;
- `NO_CONFIRMED_INBOUND` — положительный остаток есть, но подтверждённого
  входящего движения внутри горизонта нет;
- `MIXED_ORIGIN` — присутствуют перемещения, коррекции или иной непоставщицкий
  положительный входящий поток;
- `SKU_NOT_PRESENT`, `SNAPSHOT_NOT_READY`, `ANALYTICS_SCHEMA_TOO_OLD` — значение
  использовать нельзя.

При неподтверждённом происхождении `supplierOriginConfirmed=false`, а
`availableForPlanningQuantity=null`: frontend не должен считать такой остаток
гарантированным поставщицким товаром в пути, но известный физический запас остаётся
в деталях. Старое availableForPlanningQuantity deprecated. `suppliers` содержит контрагентов подтверждённых
приходов, `receiptQuantityInHorizon` и последнюю дату. Это исторический объём
приходов внутри горизонта, а не распределение текущего остатка по поставщикам.
Текущий поставщик карточки остаётся
отдельным полем и не подменяет контрагента прихода.

## Политика MIN_TVRZAP / MAX_TVRZAP

Backend не отдаёт эти значения как необъяснённые числа. Для каждого
SKU × склад формируется `orderPolicy`:

| Условие | `replenishmentMode` | Правило |
|---|---|---|
| `MIN_TVRZAP = 0` | `DO_NOT_ORDER` | на этот склад товар не заказывать |
| `MIN_TVRZAP > 0` | `FORECAST_PLUS_MINIMUM_STOCK` | к прогнозу добавить весь `reserveAboveForecast = MIN_TVRZAP`, включая 1 и 0,001 |
| `MIN_TVRZAP` отсутствует/отрицателен | `UNKNOWN` | рекомендацию заказа не формировать |

Уточнение владельца 2026-09-12: MIN=1 не является специальным признаком.
MIN=0,001 разрешает заказ и добавляет ровно 0,001. При округлении вверх эта
прибавка на границе упаковки может увеличить заказ на целую упаковку; её нельзя
молча обнулять. `FORECAST_ONLY` больше не возвращается в новых ответах.
Политика вычисляется при запросе из исходных MIN/MAX: нужна новая Java и новый
preview, пересборка существующих schema 6 snapshots не нужна. Уже открытый preview
содержит старые политики и не обновляется автоматически.

Верхний предел:

- `MAX_TVRZAP >= 9999` → `maximumStockLimited=false`, верхний лимит не
  применяется;
- `0 <= MAX_TVRZAP < 9999` → `maximumStockLimited=true`, после заказа запас не
  должен превышать `maximumStockLimit=MAX_TVRZAP`;
- отсутствующее или отрицательное значение → лимит неизвестен и возвращается
  `validationState` с ошибкой данных;
- `MIN_TVRZAP > MAX_TVRZAP` при ограниченном максимуме возвращает
  `validationState=MINIMUM_EXCEEDS_MAXIMUM` и `orderAllowed=null`: формировать
  заказ по противоречивым ограничениям нельзя.

Склад 7 «Киев ОПТ» имеет дополнительный сетевой смысл:

- если его `MIN_TVRZAP=0`, строка SKU получает
  `networkOrderPolicy.status=BLOCKED_BY_KYIV_OPT` и
  `networkOrderPolicy.orderAllowed=false`; товар нельзя заказывать для всей
  сети, даже когда на другом складе локальная политика разрешает заказ;
- если его `MIN_TVRZAP>0` и ограничения согласованы, возвращается
  `status=ALLOWED`;
- если `MIN_TVRZAP>0`, но максимум не заполнен, возвращается
  `status=ALLOWED_WITH_UNKNOWN_MAXIMUM`: сетевой запрет отсутствует, однако
  количество нельзя считать без ручной проверки верхнего лимита;
- отрицательный максимум или `MIN_TVRZAP > MAX_TVRZAP` возвращает
  `status=DATA_ISSUE` и `orderAllowed=null`;
- если snapshot schema v5 склада 7 отсутствует, устарел или SKU в нём не найден,
  сетевое разрешение равно `null`. Frontend не должен трактовать `null` как
  разрешение.

Эти правила пока описывают ограничения и резерв. Финальное количество заказа
не рассчитывается до появления подтверждённых lead time, товара в пути,
открытых заказов поставщику, MOQ и кратности поставщика.

## Ошибки

Успешный отчёт имеет HTTP 200. Фильтр никогда не игнорируется молча.

| HTTP | code | Значение |
|---|---|---|
| 400 | `UNSUPPORTED_FILTER` | неизвестный фильтр/поле сортировки |
| 400 | `UNSUPPORTED_FILTER_VALUE` | неизвестный код, SKU, cursor или значение |
| 400 | `INVALID_PERIOD` | неверный период или выход за горизонт snapshot |
| 400 | `INVALID_FILTER_MODE` | режим не ANY/INCLUDE/EXCLUDE |
| 400 | `SOURCE_FIELD_NOT_CONFIRMED` | источник фильтра/расчёта ещё не подтверждён |
| 409 | `INCOMPATIBLE_GENERATIONS` | выбранные склады имеют разные версии схемы |
| 409 | `ANALYTICS_SCHEMA_TOO_OLD` | требуется refresh schema v5 |
| 400 | `INVALID_AVAILABILITY` | неверная группа, ревизия, режим или отбор наличия |
| 409 | `ANALYTICS_CURSOR_EXPIRED` | входы отчёта/поколения изменились; начать экспорт заново |
| 503 | `SNAPSHOT_NOT_READY` | нет активного snapshot хотя бы одного склада |

Отсутствие готового snapshot склада 7 не ломает экономический отчёт: строки
возвращаются с warning `NETWORK_ORDER_POLICY_NOT_READY`, но закупочная
рекомендация считается неготовой.
Аналогично отсутствие готового транспортного источника не ломает отчёт, но возвращает warning
`IN_TRANSIT_STOCK_NOT_READY` и не даёт использовать транзит в планировании.

Тело ошибки содержит `code`, `message` и при наличии `details`.

## Безопасность и производительность

- Browser вызывает WordPress proxy; прямой доступ к MariaDB/MSSQL не нужен.
- Оба endpoint выполняют только server-side SELECT к MariaDB.
- Один query выполняется в read-only repeatable-read транзакции, поэтому не
  смешивает публикацию поколений посередине ответа.
- Snapshot остаётся единственной тяжёлой read-only операцией к ФОЛІО.


## Stockout demand estimate for purchase scenarios (2026-09-12)

When `calculation.availability` is enabled, each `warehouseGroupBreakdown` now
includes `stockoutDemand`: `status`, `method`, `salesOnAvailableDays`,
`estimatedLostSales`. Method is `SALES_ON_AVAILABLE_END_OF_DAY_DAYS_V1`.
For `MEASURED` history and at least one available day, status is `ESTIMATED` and
`estimatedLostSales = salesOnAvailableDays * stockoutDays / availableDays` (6 decimals).
The numerator uses the same group OR mask as the denominator, the exact requested
period, warehouses and movement selections, and `affects_planning_demand=1`.
A sale on a day ending out of stock remains in observed sales but is excluded from
this numerator. This is an end-of-day approximation, not recovered factual sales.
Do not divide all observed period sales by available days.

`HISTORY_NOT_READY` or `NO_AVAILABLE_DAYS` carries a null estimate, not zero.
Only current MIN>0 members contribute to availability, consistent with the existing
availability contract. No alternative movements, one-off classification, prices,
source documents or snapshot facts are modified. Queries are limited to page SKUs.
WordPress purchase profile owns the optional cap:
`observedRegularSales + min(estimatedLostSales, observedRegularSales * (K-1))`.
K=1 or zero observed sales adds zero without needing a rate. Other unknown estimates
must be reviewed when the correction is enabled. The estimate is additive to the
existing response; deploy Java, but no migration or schema 6 snapshot rebuild is
needed. An insufficient history period still needs corrected dates or fresh data.

Validation: `FolioStockoutDemandTest`, `FolioProductAnalyticsServiceTest`, and
`FolioAvailabilityMariaDbTest` (isolated loopback database `availability_test`,
`FOLIO_AVAILABILITY_TEST_PORT`). The latter tests group union, partial dates,
movement exclusions, and excludes non-planning movements from the numerator.


## Warehouse usage in saved scenarios (2026-09-13)

Optional `calculation.stockOnlyWarehouseIds: [15]` is a unique sorted subset of
`warehouseIds`; invalid, nonpositive or out-of-scope IDs fail with
`INVALID_WAREHOUSE_USAGE` (400). Omitted/empty means legacy FULL for every member.
Capabilities advertise `features.warehouseUsage` with `supported: true`, `version: 1`,
`modes: ["FULL", "STOCK_ONLY"]`. Query echoes the normalized list in
`appliedFilters.calculation.stockOnlyWarehouseIds`; it participates in cursor scope.
Clients must verify support and the applied list before accepting stock-only results.

STOCK_ONLY retains physical/reserved/free quantities, but contributes zero movement
and financial metrics (including inventory value/average), no MIN/MAX, no package/MOQ,
no physical availability and no per-warehouse order policy. Product identity metadata
is retained to identify stock rows. Network purchase policy from Kyiv OPT remains an
independent authorization rule. A missing stock row remains missing, never zero.

Availability groups are validated against the original scope, then stock-only members
are removed before daily masks, eligibility and lost-sales estimates are calculated.
Empty demand groups are omitted. A selected availability context that becomes empty
or points to a stock-only warehouse fails validation. Group breakdown warehouseIds
are the effective demand members; current stock breakdown keeps the full scope.
Example: scope [1,5,7,15], stock-only [15], Odesa input group [5,15] produces demand
breakdown [5]. WordPress combines its demand with current stock of [5,15].

No Folio writes, migration, schema increment or snapshot rebuild is needed; existing
schema 6 is required as before. Both Products and movement-summary views and exports
use this query. Tests: FolioWarehouseUsageTest, FolioProductAnalyticsServiceTest and
FolioAvailabilityMariaDbTest with a disposable availability_test database.
## Outgoing quantity addition — 2026-10-09

`metrics.expenseQuantity` is returned at totals, product and warehouse levels.
It sums `quantity` from captured movement facts with `affects_stock=1` and
`stock_direction='OUT'` under the query's period and movement filters. It is not
`soldUnits` or `regularSoldUnits`: selected transfers, assembly consumption and
other outgoing movements may contribute. Incoming returns are not subtracted.
Stock-only warehouses do not contribute movements, as with existing flow metrics.
No snapshot migration is required; schema7 already contains these source facts.
This display field does not change procurement demand or its one-off exclusion.
WordPress purchase previewVersion8 uses it in the stock summary and CSV/XLSX;
missing fields from an older backend must display unknown, never zero or sales.


## Единый текущий срез для заказа поставщику (contract v2)

Java/WordPress deploy подтверждён 2026-10-11. Полный Pebeo preview загрузил
1046 корней, но текущий срез был отклонён по timeout; итоговый заказ ещё не
принят. Исправление параметров ниже требует нового Java deploy и native preview. Обычный analytics query и transit v3
по-прежнему читают снимки и не объявляют их согласованными.

`POST /admin/folio/product-analytics/current-network-stock`, `X-Auth-Token` из
`lavka.token`; отсутствующий runtime token —503, неверный —401, неверный scope —400.
Ответ `Cache-Control: no-store`. Пример:

```json
{"sourceDatabase":"Paint_Ua","warehouseIds":[1,5,7,9,10,15],
 "analysisWarehouseIds":[1,5,7,15],"rootSkus":["P-025-010"],"asOfDate":"2026-10-14"}
```

`analysisWarehouseIds` — непустое подмножество полного scope; по ним проверяются
роли BALL4 и BALL2. Полный scope включает все склады анализа и транспорта и склад
сетевой закупочной политики №7. ID сортируются и дедуплицируются. Разрешены только
Paint_Ua/Paint_Rus, фактический DB_NAME проверяется. Лимиты:100 складов,
10000 корней/вершин,200000 сочетаний SKU×склад,200000 строк каждого рецепта.
Превышение и timeout не возвращают усечённый успешный результат.

DAO `FolioCurrentNetworkStockDao` использует один `mssqlTransactionManager`,
read-only SERIALIZABLE transaction,60с; каждая параметризованная выборка stock
и account lines использует HOLDLOCK и timeout15с. Пакеты по300 SKU соблюдают
лимит2100 параметров SQL Server2000. `FolioAssemblyDao` читает рецепты и признаки
в этой же source transaction. Нет NOLOCK, UPDLOCK, source writes, MariaDB/HTTP
вызовов под удерживаемыми блокировками. Конкурирующая запись может кратко ждать;
при timeout preview завершается ошибкой, обхода защиты или KILL нет.

`asOfDate` — дата запуска preview в формате YYYY-MM-DD. Она задаёт одинаковое с
балансом клиента окно шести календарных месяцев, включая весь этот день.

Ответ: `ok:true, version:2, captureId:<UUID>, sourceDatabase,
method:FOLIO_SERIALIZABLE_READ, startedAt, capturedAt, warehouseIds,
analysisWarehouseIds, preorderAsOfDate, assemblyGraph, cards, preorderReservations`.
`preorderReservations` содержит только `sku, warehouseId, documentId, lineId,
quantity`: положительные текущие строки активных неучитываемых счетов `С` с
`*РАЗОВАЯ` и дополнительной информацией `ПРД`, без данных клиента. Учитываются
только строки складов анализа; архивы и платежи не читаются. Время UTC ISO8601; capturedAt
зафиксировано после всех чтений, пока source locks ещё удерживаются. Это новый
source cut, не старое snapshot generation. Capture хранится только в preview;
повторный запрос читает новый cut, adjustment/export используют уже принятый cut.
Продажи, прибыль и дни отсутствия остаются из активных аналитических снимков.

Каждый элемент `cards`: `sku, warehouseId, status, physicalQuantity,
availableQuantity, reservedQuantity, orderPolicy, internalTransferAccounts`.
Выдаётся полная матрица графа×scope. Отсутствующая карточка имеет
`status:SKU_NOT_PRESENT` и неизвестные количества (null), никогда нули.
`INVALID_STOCK` обозначает null quantity или отрицательный physical−free;
`INTERNAL_TRANSFER_RESERVE_MISMATCH` — сумма внутренних счетов выше общего резерва.
Данные другого товара не исправляются и не подменяются.

Источник физического количества — SCL_ARTC.KON_KOLCH, свободного —REZ_KOLCH,
резерв=physical−free. MIN/MAX используют тот же Java warehouseOrderPolicy,
что snapshot API. Активные внутренние счета классифицирует существующий
FolioProductMovementClassifier: движение и документ С, учитываемые строка и шапка,
операция *ПЕРЕМЕЩЕНИЕ, без возврата, положительное количество. Дата не ограничивается
горизонтом продаж. Accounts суммируются по SKU×sourceWarehouse×technical documentId;
ответ account содержит sourceWarehouseId,documentId,quantity. Получатель не влияет.
Клиентские резервы и уже отгруженные расходы не восстанавливаются.

WordPress previewVersion10 проверяет полный scope, матрицу, арифметику резервов и
неизменный assembly revision, затем заменяет только текущие остатки и policies.
Исторические stock metrics сохраняются отдельно для аудита. Производная модель
транзита v4 привязывает каждый источник к тому же captureId: доступно
max(0,free+internalTransferReserve). Общий пул распределяется один раз единственной
закупочной группе; связанные группы получают пополнение внутренним маршрутом.
При нескольких независимых закупочных группах распределение требует ручного ввода.
Это не новый контракт analytics query v3 и не основание выставлять confirmed=true
у независимых historical generations.

Проверки: FolioCurrentNetworkStockControllerTest,FolioCurrentNetworkStockDaoTest,
FolioAssemblyGraphTest,FolioTransitAnalyticsTest; consumer tests описаны в WordPress
операционном runbook. Неизвестные stock/рецепты блокируют связанные SKU, а не
превращаются в нулевую потребность. Новый заказ/резерв/приходник не создаётся.

### Проверка legacy плана и таймаутов 2026-10-11

На Paint_Ua полный current-network-stock завершился отказом через60,2с:
внутренняя выборка SCL_MOVE превысила transaction deadline; Hikari закрыл jTDS
connection и сообщение rollback скрыло исходный SQLTimeoutException. Частичный
срез не принят, количества не заменены нулями. История корней сохранена.

Живые metadata подтвердили NAME_PREDM varchar(20), TYPDOCM_PR varchar(1),
MOVE_I2(NAME_PREDM,DATE_PREDM,ID_SCLAD), MOVE_I1(UNICUM_NUM,NAME_PREDM,ID_SCLAD).
jTDS Unicode bind сравнивал nvarchar с индексированным varchar. Параметры SKU
теперь явно CAST(? AS varchar(100)) (весь API input bound, без усечения), тип
документа CAST(? AS varchar(1)). Индексы/план принудительно не меняются.
Read-only SERIALIZABLE probe на1052SKU/6складах, четыре пакета, вернул355строк
за9,8с; диагностический вариант с hints вернул те же355 за3,6с, но hints
не входят в код. Это проверка SQL, не подтверждение готовой заявки в HTTP UI.

Ограничение15с применяется PreparedStatementSetter после JdbcTemplate timeout
settings: берётся min(15, оставшееся время транзакции), поскольку Spring может
перезаписать timeout, заданный в PreparedStatementCreator. Тесты проверяют
как общий60с deadline, так и оставшиеся3с. Транзакция и неизвестные карточки
сохраняют прежний контракт; бизнес-фильтр счетов не меняется.

Полный исправленный FolioCurrentNetworkStockDao также проверен в production
контейнере отдельным минимальным Spring context без web/schedulers: реальный
mssqlTransactionManager и read-only SERIALIZABLE, те же1046корней/6складов,
graph1052вершины,6312карточек за14,9с (6276 CAPTURED,36 SKU_NOT_PRESENT).
Срез получен и сохранён после успешного commit чтения. Рабочий HTTP service
не заменялся; это native DAO integration evidence, а не acceptance нового
HTTP endpoint после deploy. Отсутствующие36карточек не заменены нулями.

Проверено: 2026-10-11, production после повторного deploy. Штатный WordPress
previewVersion10 прошёл12страниц через установленный Java HTTP API, complete=true.
Current capture `adca531d-4ed4-43b4-acba-3f6dba1159c8` принят после commit чтения,
capturedAt14:02:56 UTC; интервал startedAt—capturedAt9,1с. Scope1052вершины×6складов,
все6276карточек1046исторически загруженных корней CAPTURED. Шесть детей без
аналитической истории остаются на проверке. Ни HTTP-ответы, ни Capture не подменялись.
Экспорт прошёл свежие recipe/price guards; штатная PHP-модель дала238SKU/3604шт.
Это acceptance установленного endpoint в дополнение к прежней прямой DAO-проверке.

### Current-stock preorder SQL regression (2026-10-15)

The preorder query explicitly adds a separator between `WHERE` and the shared
predicate. Java text blocks strip trailing spaces, so a space before their closing
delimiter is insufficient and produced `WHEREn.TYPE_DOC` on SQL Server.
The DAO regression test checks the actual prepared SQL boundary. This is a Java-only
fix; deploy the corrected backend and start a new purchase preview. Incomplete
previews remain non-exportable; no Folio data or schema changes are required.


## Ассортиментный отчёт для клиентов WooCommerce

`POST /admin/folio/assortment/supplement` предназначен для WordPress. Обязателен действующий `X-Auth-Token`. Тело запроса содержит `sourceDatabase: "Paint_Ua"`, даты `from` и `through` включительно (до 365 дней) и `publishedWarehouses` — положительные ID складов с активным аналитическим снимком, не более 128.

Сервис читает строки действующих учитываемых расходных накладных и клиентских возвратов на всех остальных складах и применяет общий классификатор движений. Возвращает исходный период и источник, отсортированный список уникальных ID опубликованных складов и `rows` с полями `sku`, `org`, `units`, `salesAmount`. Поле `turnoverVersion: 1` подтверждает наличие сумм даже при пустом результате. Фактическая сумма строк берётся из `SCL_MOVE.SUM_PREDM` и передаётся десятичной строкой. Возврат уменьшает и сумму, и количество. Количество передаётся десятичной строкой со знаком. Продажа увеличивает количество, возврат уменьшает его. Пара опускается, только когда и количество, и сумма равны нулю. Пустой массив означает успешную проверку этих складов.

WordPress сводит результат с движениями по опубликованным складам до отбора по покупателю. Ключи других контрагентов остаются на сервере. Ответ помечен `no-store`. Ошибка чтения, отсутствие токена на сервере или превышение лимита в 50 000 агрегированных пар не позволяют опубликовать частичный отчёт. Миграции и запись в ФОЛІО не требуются.

### Разовые продажи в аналитике и закупках

Опциональный параметр `calculation.oneOffSales` принимает `INCLUDE` или `EXCLUDE`. Без параметра сохраняется прежняя фильтрация. Поддержку показывает `features.oneOffSales.version = 1`. Режим возвращается в `appliedFilters.calculation` и входит в проверку курсора.

`INCLUDE` пропускает учтённые финансовые продажи с `demand_mode=ONE_OFF_ORDER` через ограничения `operationKinds` и `demandModes`. Прочие условия, включая тип документа, период, склад и контрагента, сохраняются. `EXCLUDE` удаляет только эти продажи. Классификация движений, остатки и резервы не меняются. В режиме включения продажи за дни наличия для оценки упущенного спроса также включают разовые продажи. Поля `regularSoldUnits` и `oneOffSoldUnits` остаются раздельными. Для закупки клиент суммирует их один раз при включении.
