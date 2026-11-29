# ACCOUNT WRITE MAPPING

Статус: предварительный mapping для Java API `/admin/folio/accounts`.

Важно: исходный снимок `UNICUM_NUM = 752327` не найден, но 2026-07-22 добавлен рабочий Excel-снимок `/Volumes/BackUp/Nakl_field.xls` со сравнением:

- `753529` — видимый счёт ФОЛИО;
- `753538` — счёт, созданный API, но неполный и не отображающийся в реестре;
- `753546` — новый ручной счёт ФОЛИО с заполненными реквизитами.

Поэтому ниже разделены:

- поля, подтверждённые текущими docs/экспериментами;
- поля, подтверждённые Excel-сравнением как обязательные/нужные для API;
- поля, которые всё ещё нельзя заполнять “по догадке”.

## Важное про коды типов документов

Для ФОЛИО коды типов документов — кириллические символы:

| Код | Unicode | Значение |
|---|---|---|
| `Р` | `U+0420` | расходная накладная |
| `П` | `U+041F` | приходная накладная |
| `С` | `U+0421` | счёт |

Не использовать латинские `P`/`C`. В SQL-результатах они выглядят похоже, но ФОЛИО UI различает их. Для счёта нужно `TYPE_DOC = 'С'` и `TYPDOCM_PR = 'С'`.

## SCL_NAKL

| API-поле | Таблица | Колонка | Правило | Подтверждение |
|---|---|---|---|---|
| `id` | `SCL_NAKL` | `UNICUM_NUM` | allocator | PK, docs: `SCL_NAKL.UNICUM_NUM` |
| `documentNumber` | `SCL_NAKL` | `N_PLAT_POR` | числовой номер, bind как `BigDecimal`; значения `WEB-...` сюда писать нельзя | live schema: `N_PLAT_POR float NOT NULL` |
| account type | `SCL_NAKL` | `TYPE_DOC` | константа `С` для счёта, кириллическая буква Es `U+0421`, не латинская `C` | live snapshot: existing accounts with `N_PLAT_POR=123456829/123456830` have `TYPE_DOC=С` |
| `documentDate` | `SCL_NAKL` | `DATE_P_POR` | напрямую | docs: поле даты документа, требуется подтверждение снимком |
| `totalAmount` | `SCL_NAKL` | `SUM_POR` | сумма строк `SUM_PREDM` | docs: сумма документа, точность требует проверки на ФОЛИО |
| `comment` | `SCL_NAKL` | `DOPN_SCHET` | напрямую | docs: поле присутствует; бизнес-смысл требует подтверждения снимком |
| active/status | `SCL_NAKL` | `STND_UCHET` | `1` для созданного, `0` для мягкой отмены | проектный эксперимент по учитываемости, требует проверки удаления/архива |

При создании счёта итог берётся из всех сохранённых строк. У предзаказа ПРД строки имеют `STND_UCHET=0`: сумма входит в баланс предзаказов, складской остаток не резервируется. При отмене учитываемого счёта отключённые строки исключаются из пересчёта. Обновление сервиса действует для новых счетов.

## SCL_NAKL поля для видимости в UI ФОЛИО

Эти поля не все являются обязательными для SQL `INSERT`, но сравнение видимого счёта `753529`, тестового счёта `753538` и ручного счёта `753546` показывает, что без части из них документ может не отображаться или отображаться неполно в программе ФОЛИО.

| Поле | Видимый 753529 | API 753538 | Ручной 753546 | Пометка в Excel | Статус |
|---|---|---|---|---|---|
| `NALOG_POR` | `НДС` | `NULL` | `НДС` | обязательно = `НДС` | заполнять константой/конфигом |
| `PRCNT_POR` | `20` | `NULL` | `20` | обязательно = `20` | заполнять константой/конфигом |
| `STND_UCHET` | `1` | `1` | `1` | обязательно; нужен в API | уже пишется; нужно явно описать смысл в API |
| `L_CP1_PLAT` | `Киев КиО сборка` | `NULL` | `КиОПТ сборка` | источник информации; нужен в API | добавить в расширенный request |
| `L_CP2_PLAT` | `сч не найдно Дзюбак` | `NULL` | `Инф Тест` | дополнительная информация; нужен в API | добавить в расширенный request |
| `OPLATA_SCH` | `0` | `0` | `0` | обязательно | заполнять `0`, пока нет оплаты |
| `CONTR_POR` | `NULL` | `NULL` | `20%` | вид контракта цены из справочника; нужен в API | добавить в расширенный request |
| `NOT_NAL` | `1` | `0` | `1` | обязательно; нужен в API | добавить в request/конфиг |
| `VALUTROUBL` | `1` | `0` | `1` | обязательно; всегда истина | заполнять `1` |
| `COD_VALUT` | `4` | `NULL` | `4` | обязательно | заполнять из конфигурации/справочника валют |
| `SUM_VALUT` | `4.88` | `NULL` | `0.36` | обязательно | рассчитывать/передавать после подтверждения правила курса |
| `PRCN2_POR` | `0` | `NULL` | `0` | обязательно; всегда `0` | заполнять `0` |
| `VOZVRAT_PR` | `0` | `0` | `0` | обязательно; нужен в API | добавить в request/конфиг |
| `CHAST_OPLT` | `0` | `0` | `0` | обязательно | заполнять `0`, пока нет частичной оплаты |
| `TYPE_DOC` | `С` | `С` | `С` | обязательно | уже пишется кириллической `С` |
| `ORGANIZNKL` | `ТРАНСПКО` | `NULL` | `Баевская Людмила Александровна` | обязательно; нужен в API | добавить в request |
| `MY_ORGANIZ` | `КИЕВ ОПТ` | `NULL` | `CLASSIC` | обязательно; нужен в API | добавить в request |
| `CONTRLDATE` | `2026-07-27` | `NULL` | `2026-07-27` | обязательно; нужен в API | добавить в request |
| `FAMILY` | `boss` | `NULL` | `coboss` | обязательно; нужен в API | добавить в request/пользователь ФОЛИО |
| `SUM_ROZN` | `380` | `NULL` | `20` | обязательно; считать розничную сумму по справочнику товаров | рассчитывать по подтверждённому правилу |
| `OTMETKA` | `0` | `0` | `0` | обязательно | заполнять `0` |
| `VID_DOC` | `*ПЕРЕМЕЩЕНИЕ` | `NULL` | `*ПРЕДОПЛАТ` | из справочника типов операций; нужен в API | добавить в request, не фиксировать `*РАЗОВАЯ` |
| `BRIEFORG` | `ТРАНСПКО` | `NULL` | `БАЕВСКАЯ` | источник информации; нужен в API | добавить в request/derive |
| `ID_SCLAD` | `7` | `NULL` | `7` | обязательно; нужен в API | писать в шапку из `warehouseId` |
| `CREATEDATE` | timestamp | `NULL` | timestamp | обязательно; нужен в API | писать текущую дату/дату создания |
| `CORRDATE` | timestamp | `NULL` | `NULL` | нужен в API | необязательное: пусто до коррекции или equals created after confirmation |
| `WHO_CORR` | `nastya_k` | `NULL` | `NULL` | обязательно из справочника; нужен в API | требует решения: пользователь ФОЛИО или nullable для нового счёта |
| `IS_NALPROD` | `138` | `NULL` | `138` | обязательно | заполнять из конфигурации/справочника |
| `NDS_TORGN` | `0` | `NULL` | `0` | обязательно | заполнять `0` |

Следующий безопасный шаг — расширить DTO/конфиг шапки счёта и `INSERT SCL_NAKL` только этими подтверждёнными полями. Особенно важны для реестра: `VID_DOC`, `ORGANIZNKL`, `MY_ORGANIZ`, `BRIEFORG`, `ID_SCLAD`, `CREATEDATE`, `FAMILY`, `CONTRLDATE`, налог/валюта.

## SCL_MOVE

| API-поле | Таблица | Колонка | Правило | Подтверждение |
|---|---|---|---|---|
| `lineId` | `SCL_MOVE` | `RECNO` | генерируется SQL Server IDENTITY; читать через JDBC generated keys, fallback `@@IDENTITY` на том же соединении | live schema/runtime: explicit RECNO insert rejected because IDENTITY_INSERT is OFF; separate `SCOPE_IDENTITY()` call returned NULL |
| `id` | `SCL_MOVE` | `UNICUM_NUM` | ссылка на `SCL_NAKL.UNICUM_NUM` | FK по docs |
| line number | `SCL_MOVE` | `NUM_PREDMT` | следующий номер строки внутри документа | docs: поле строки, требует снимка |
| `sku` | `SCL_MOVE` | `NAME_PREDM` | напрямую | FK: `SCL_ARTC.COD_ARTIC` |
| `warehouseId` | `SCL_MOVE` | `ID_SCLAD` | напрямую | FK: `SCL_ARTC.ID_SCLAD` |
| `documentDate` | `SCL_MOVE` | `DATE_PREDM` | дата документа | существующий mapper читает поле движения |
| account type | `SCL_MOVE` | `TYPDOCM_PR` | константа `С`, кириллическая `U+0421`; должна совпадать с `SCL_NAKL.TYPE_DOC` | docs: `Scl_Move.Typdocm_Pr = Scl_Nakl.Type_Doc`; live schema: `varchar(1)`; live account rows have `С` |
| movement kind | `SCL_MOVE` | `VID_DOC` | значение типа операции из справочника, должно быть согласовано с `SCL_NAKL.VID_DOC` | live rows: `753524=*РАЗОВАЯ`, `753529=*ПЕРЕМЕЩЕНИЕ`; Excel: `753546=*ПРЕДОПЛАТ` |
| `quantity` | `SCL_MOVE` | `KOLTREB_PR` | напрямую | docs: требуемое количество; требует снимка |
| `quantity` | `SCL_MOVE` | `KOLC_PREDM` | напрямую | эксперимент: резерв уменьшается на количество |
| `price` | `SCL_MOVE` | `CENA_PREDM` | напрямую, `BigDecimal` | docs: цена строки; точность требует проверки |
| `amount` | `SCL_MOVE` | `SUM_PREDM` | `price * quantity` | docs: сумма строки; точность требует проверки |
| active/status | `SCL_MOVE` | `STND_UCHET` | `1` для активной строки, `0` при мягкой отмене всего счёта | требует проверки удаления/архива |
| organization short name | `SCL_MOVE` | `ORG_PREDM` | перенос из `SCL_NAKL.BRIEFORG` | Структура7.doc: `Scl_Move.Org_Predm = Scl_Nakl.BriefOrg` |
| document number | `SCL_MOVE` | `NUMDOCM_PR` | перенос из `SCL_NAKL.N_PLAT_POR` | Структура7.doc |
| document suffix | `SCL_MOVE` | `NUMDCM_DOP` | перенос из `SCL_NAKL.DOPN_SCHET` | Структура7.doc |
| payment kind | `SCL_MOVE` | `NOT_NAL` | перенос из `SCL_NAKL.NOT_NAL` | Структура7.doc |
| contract | `SCL_MOVE` | `CONTRACT_N` | перенос из `SCL_NAKL.CONTR_POR` | Структура7.doc |
| currency price | `SCL_MOVE` | `VALUT_CENA` | `item.currencyPrice`, по умолчанию `0` | Структура7.doc |
| currency code | `SCL_MOVE` | `COD_VALUT` | конфигурация/справочник валют | Структура7.doc; `VALUTCOD` |
| currency amount | `SCL_MOVE` | `SUM_VALUT` | `item.currencyAmount`, по умолчанию `0` | Структура7.doc: `VALUT_CENA * KOLC_PREDM` |
| ruble/currency flag | `SCL_MOVE` | `VALUTROUBL` | перенос из `SCL_NAKL.VALUTROUBL` | Структура7.doc |
| retail amount | `SCL_MOVE` | `SUM_ROZN` | `item.retailAmount`, по умолчанию `price * quantity` | Excel/comment: розничная сумма |
| ball sums | `SCL_MOVE` | `BALL1..BALL5` | `SCL_ARTC.BALL1..BALL5 * quantity` | Структура7.doc: в `SCL_MOVE` это суммы баллов; `SCL_ARTC` хранит баллы товара |

## Справочные значения API

| API-поле | Справочник/таблица ФОЛИО | Правило |
|---|---|---|
| `warehouseId` | `SCLAD_R` | должен существовать; также используется для поиска товара в `SCL_ARTC` |
| `sku` | `SCL_ARTC` | пара `sku + warehouseId` должна существовать |
| `folioOperationKind` | `VID_OPER` | тип операции; пишется в `VID_DOC` шапки и строк |
| `priceContractType` | `_KONTRCT` | контракт/тип цены; переносится в `SCL_MOVE.CONTRACT_N` |
| `payerName` / `payerShortName` | `_PARTNER` | организация и краткое имя внешней организации |
| `sourceInfo` | `_RECLAMA` | источник информации |
| `additionalInfo` | `DOP_INF` | дополнительная информация |
| `folioUser` | пользователи ФОЛИО | автор/корректор документа |

## SCL_ARTC

| API-поле | Таблица | Колонка | Правило | Подтверждение |
|---|---|---|---|---|
| `sku` | `SCL_ARTC` | `COD_ARTIC` | поиск товара | docs |
| `warehouseId` | `SCL_ARTC` | `ID_SCLAD` | поиск складской строки | docs |
| physical stock | `SCL_ARTC` | `KON_KOLCH` | только читать, не изменять для счёта | эксперимент |
| available stock | `SCL_ARTC` | `REZ_KOLCH` | создание/добавление/увеличение: минус количество; уменьшение/удаление/отмена: плюс количество | эксперимент |

## Идемпотентность

| API-поле | Таблица | Колонка | Правило | Подтверждение |
|---|---|---|---|---|
| `externalRequestId` | `LAVKA_FOLIO_ACCOUNT_REQUESTS` | `EXTERNAL_REQUEST_ID` | отдельная техническая таблица, не штатная таблица ФОЛИО | требование API |
| created account id | `LAVKA_FOLIO_ACCOUNT_REQUESTS` | `UNICUM_NUM` | ссылка на созданный документ | требование API |

## UNKNOWN / REQUIRES CONFIRMATION

Нельзя заполнять случайными значениями до подтверждения правила:

- обязательные `NOT NULL` поля `SCL_NAKL`, если они есть в конкретной базе и не перечислены выше;
- обязательные `NOT NULL` поля `SCL_MOVE`, если они есть в конкретной базе и не перечислены выше;
- правило расчёта `SUM_VALUT`, `VALUT_CENA`, валютного курса и `COD_VALUT`;
- точное правило для `SUM_ROZN`: Excel-комментарий говорит считать розничную сумму по справочнику товаров;
- поля партии, срока, налогов и служебных идентификаторов строки;
- связь с партнёром/контрагентом `partnerId`;
- необходимость и обязательный набор полей `SCL_ADDN` для видимости/открытия счёта в ФОЛИО UI;
- штатный алгоритм генерации `UNICUM_NUM`, если он есть в ФОЛИО;
- поведение удаления всего счёта: физическое удаление, архивы `SCL_ARCN/SCL_ARCM/SCL_ARCR`, статусы, возврат резерва.

## Контрольная точка перед production write

Перед включением записи в реальную базу нужно получить:

1. `SELECT * FROM SCL_NAKL WHERE UNICUM_NUM = 752327`;
2. `SELECT * FROM SCL_MOVE WHERE UNICUM_NUM = 752327 ORDER BY NUM_PREDMT, RECNO`;
3. `SELECT * FROM SCL_ADDN WHERE UNICUM_NUM = 752327`;
4. схему `NOT NULL`/default для `SCL_NAKL` и `SCL_MOVE`.

После этого mapping нужно обновить и только затем расширять `INSERT`.
