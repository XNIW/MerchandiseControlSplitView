# TASK-144 — Sync automatica, recovery non bloccante e UX offline Android

## Informazioni generali

| Campo | Valore |
|---|---|
| ID / File task | TASK-144 / `docs/TASKS/TASK-144-mobile-sync-recovery-offline-ux-android.md` |
| Stato / fase corrente | **BLOCKED / REVIEW** (gate locali conclusi, prove applicative esterne mancanti) |
| Responsabile attuale | **COORDINATOR / REVIEWER-INTEGRATOR — review e lane CI/app/TEST** |
| Priorità / area | ALTA / sync, recovery, locale e presentazione |
| Creato / ultimo aggiornamento | 2026-10-15 / 2026-10-16T06:00:27.497056+00:00 |
| Ultimo agente | CODEX_MOBILE_EXECUTOR |
| Coordination key | MOBILE_SYNC_RECOVERY_OFFLINE_UX |
| Verdetto documentale | PLANNING_COMPLETE / READY_FOR_EXECUTION; execution non iniziata |

## Mandato / override e dipendenze

Il mandato utente autorizza esplicitamente Codex planner/coordinatore, task/master/documenti, analisti read-only e futuro executor/reviewer distinti. Non autorizza patch applicative in questo turno. Override registrato rispetto al ruolo executor storico, senza modificare AGENTS/CLAUDE. TASK-143 è sospeso **BLOCKED**, ultima fase FIX e prove preservate. Nessun branch creato né DONE dichiarato.

Controparte [iOS TASK-145](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/TASKS/TASK-145-mobile-sync-recovery-offline-ux-ios.md). [Dossier canonico](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/README.md), [contratto condiviso](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/CONTRACT.md), [riferimento Supabase](/Users/minxiang/Desktop/MerchandiseControlSupabase/docs/mobile_sync_recovery_offline_ux_planning_reference.md). Nessuna copia divergente del contratto nel repo Android.

## Scopo e stato attuale

Preservare lavoro offline nello scope autorizzato, riprendere automaticamente pending/recovery transitori, limitare errori a dati indipendenti quando sicuro e mostrare informazioni veritiere. HEAD/main/origin/main/GitHub `4b74ed5cfb4e4bce024513561e7dc1b6998003ae`, CI38623121443 SUCCESS preesistente. Tre entry point richiesti letti su GitHub e byte-identici al checkout. Dirty toolchain e untracked TASK140F/tools/IDE preservati.

Installazione Emulator API35 Android15, app1.0(1) DEBUGGABLE, APK SHA256 `1510010be33b2201343e2fcf97b188034b71f56eb95fb76813c74be8c8d8bb3e`; source/config equivalence **UNKNOWN**, nessun test runtime eseguito. Recuperare receipt prima di attribuire a questo APK i finding statici. Fonte backend attuale in Admin migration; workspace Supabase storico non Git, live schema non verificato oggi.

## Cosa cambia / non incluso

Retry automatico oltre la singola finestra per errori transitori, dati locali usabili se qualificati, date corrette e banner pertinenti. Restano split local/cloud già integrato, NavHost stabile, scope/revoca, transaction/ACK/recovery overlay, price/history/tombstone e dipendenze esistenti. Nessun secondo motore, refactor ampio, nuova dipendenza, API pubblica, reset/install, migration o deploy implicito.

## Planning — Codex su override

[RCA canonica](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/ROOT_CAUSE_ANALYSIS.md): AND-R01 recovery5 tentativi senza successore; AND-R02 history250ms e 429/5xx unknown; AND-Q01 outbox transient permanentemente esclusa dopo5; AND-Q02 decode malformed abortisce loop; AND-D01 lastSuccessAt da esito non qualificato/replay; AND-U01 FAILED generico persistente. AND-L01 cold auth→SignedOut è scenario da riprodurre prima di patch; AND-P01 costo proof no-work confermato come percorso, impatto non misurato. Finding iOS include budget3 persistente e conteggio falso localOnly, differenze native da mantenere distinte.

File/simboli candidati, sotto `app/src/main/java/com/example/merchandisecontrolsplitview/`:

- `MerchandiseControlApplication.kt`: `schedulePendingBusinessRecovery` e auth/lifecycle admission.
- `data/CatalogAutoSyncCoordinator.kt`, `HistorySessionPushCoordinator.kt`, `SyncErrorClassifier.kt`, `SupabaseShopSyncReadRemoteDataSource.kt`: retry/categorie/Retry-After, nessun nuovo coordinator.
- `data/InventoryRepository.kt`, `SyncEventModels.kt`: retry eligibility e decode per-entry; `BusinessWriteAttempt.kt` solo dopo RED/dipendenze.
- `data/CatalogSyncStateTracker.kt`, `viewmodel/CatalogSyncViewModel.kt`: tempo/scope/esito qualificato.
- `ui/components/CloudSyncIndicator.kt`, `ui/navigation/NavGraph.kt`, `ui/screens/OptionsScreen.kt`, `app/src/main/res/values*/strings.xml`: UI/lingue.
- `data/SupabaseAuthManager.kt`, `ShopContext.kt`, `Task126BusinessDataScopeRuntimeGuard.kt`: auth locale condizionale, nessuna guardia rimossa.
- `data/ShopSyncRecoveryCoordinator.kt`: principalmente regressioni/profiling; non riscrivere overlay/manifest/cutover esistenti.

Test specifici e batch in [IMPLEMENTATION_PLAN](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/IMPLEMENTATION_PLAN.md). Fasi0 baseline/owner;1 RED;2 capacità/shell solo gap provati;3 retry;4 integrity/independence;5 UI;6 collaudo/performance;7 review/consolidamento. Nessun general sync WorkManager attuale: PriceBackfillWorker è distinto. Catalog realtime callback non è collegata dall'app (poll bounded), History realtime sì; non introdurre listener per somiglianza con iOS.

## Decisioni e alternative

| Decisione | Alternativa scartata / motivazione |
|---|---|
| Window bounded con successore transient scope-bound | Trigger manuale obbligatorio o loop veloce non soddisfano liveness/efficienza |
| Conservare record invalido e isolare soltanto indipendenti | Catch-all/skip sigillo corrotto viola integrità |
| Timestamp dell'esito all'origine | `now` in VM/recomposition inventa un successo |
| Auth cold-start da RED prima della patch | Togliere SignedIn guard alla cieca rischia accesso foreign |
| Misurare proof no-work prima di ottimizzare | Cache indiscriminata può saltare corruzione/revoca |

## Criteri di accettazione

CA01–CA12 vincolanti nella [matrice canonica](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/TEST_MATRIX.md). B=BUILD, S=STATIC, E=Emulator, M=MANUAL; UNIT distinto da runtime.

| CA | Oggetto Android | Tipo | Stato / casi |
|---|---|---|---|
| CA01 | Baseline, config/build e WIP | S/B | NOT_RUN candidato; baseline S eseguita |
| CA02 | Offline locale e Save | UNIT/E | NOT_RUN T01/T02/T06/T14 |
| CA03 | Retry/queue oltre5 e restart | UNIT/E | NOT_RUN T03–T05 |
| CA04 | Revoca/scope/callback | UNIT/E | NOT_RUN T06/T07/T12 |
| CA05 | ChangedFields/conflitti | UNIT/E | NOT_RUN T08/T09 |
| CA06 | Atomicità/replay/ACK/prezzi | UNIT/E | NOT_RUN T03/T10/T13/T16 |
| CA07 | Per-item independence/barriere | UNIT/E | NOT_RUN T11 |
| CA08 | Recovery A–G e overlay | UNIT/E | NOT_RUN T07/T12–T14 |
| CA09 | Timestamp/esiti/banner | UNIT/E | NOT_RUN T15/T19 |
| CA10 | Layout/lingue/TalkBack | E/M | NOT_RUN T14/T18 |
| CA11 | Due direzioni/performance | E/B | NOT_RUN T16/T19/T20 |
| CA12 | Gate/review/integration | B/S/M | NOT_RUN |

## Matrice test

[T01–T20 completi](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/TEST_MATRIX.md) con precondizioni, fault, esiti local/remote/UI, strumenti e prove. Registro iniziale Android: **T01, T02, T03, T04, T05, T06, T07, T08, T09, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20 = NOT_RUN** (execution non iniziata). `docs/CODEX-EXECUTION-PROTOCOL.md` e DoD UX del master si applicano alla futura execution; compile androidTest non equivale a esecuzione. T20 conserva target3s foreground sano e30 campioni/direzione p50/p95/max su dataset sintetico locale20k/40k+; nessun bulk nel negozio reale.

## Rischi rimasti

APK/source/config non allineati per prova, timeout backend non attribuito, cold auth e writer dependency da riprodurre, retry storm o stale timers, contesa no-work non misurata. Guard di generazione/cancellation e validazione ricevute vanno preservati. Review indipendente richiesta; gate fisici, accessibilità e runtime non dedotti dalla CI.

## Check planning / tracking

✅ ESEGUITO S: sorgenti/GitHub/tracking/contratti e dossier con CA/handoff; WIP preservato. ❌ NON ESEGUITO build/lint/warning/JVM/Emulator: documentazione soltanto, N/A build di fase e NOT_RUN test applicativi. ⚠️ NON ESEGUIBILE qui acceptance live finale: manca source/config receipt APK e ammissione fixture/runtime; non impedisce preparazione dei test isolati dopo assignment.

## Handoff

[Handoff completo all'executor distinto](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/EXECUTION_HANDOFF.md). Attendere assegnazione successiva prima di EXECUTION; partire da RED window recovery/outbox transient, malformed head e timestamp replay. Un owner writer per repo, risorse pesanti serializzate. Reviewer indipendente usa [checklist](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/REVIEW_CHECKLIST.md); dopo FIX sempre REVIEW, mai DONE automatico.

## Execution / Review / Fix / Chiusura

### Execution — raccordo canonico TASK-146 e integrazione Android — 2026-11-07

**Stato corrente.** TASK-144 resta **BLOCKED, assorbita senza DONE** nella iOS TASK-146 canonica, ACTIVE / EXECUTION, repository iOSMerchandiseControl, file `docs/TASKS/TASK-146-mobile-consolidation-domain-readiness-pos.md` e relativo registro. Le informazioni, i criteri, gli esiti e gli handoff del 16 ottobre presenti sopra e sotto restano snapshot storici; non assegnano una seconda execution Android.

**Override utente e pubblicazione.** Il mandato di consolidamento cross-repository autorizza questo raccordo documentale e la sua pubblicazione tramite PR normale anche con TASK-144 BLOCKED, senza riaprire il task o riscriverne planning e criteri. Il codice Android è integrato con [PR #32](https://github.com/XNIW/MerchandiseControlSplitView/pull/32), merge `d3b82d36179e3fa3f9fc9c80c2e033fcc512d3a7`, da head `382bb819fa69d2f54adeca90f9e1469a579a84e0`. Evidenze applicative e limiti correnti restano nel task canonico e nella PR; questa nota non attribuisce nuovi PASS runtime. L'utente ha differito il solo gate offline OS reale iOS per assenza di dispositivi fisici; il resto dell'esecuzione e dell'integrazione continua. Campagne statistiche DIFFERITE, nessun DONE, produzione o distribuzione client.

**File modificati:** `docs/MASTER-PLAN.md` e questo file, soltanto per il raccordo corrente. Codice applicativo, configurazione, risorse, test e WIP del checkout primario restano preservati.

| Check | Stato | Evidenza / limite |
|---|---|---|
| Coerenza con il mandato | ✅ ESEGUITO — STATIC | Fonte canonica TASK-146 unica, assorbimento senza DONE e override esplicito |
| Perimetro e conservazione | ✅ ESEGUITO — STATIC | Diff limitato ai due documenti; albero del codice identico a main `d3b82d36`; planning, CA e handoff storici conservati |
| Build, lint e warning locali | ❌ NON ESEGUITO — N/A | Eccezione documentazione/governance di AGENTS.md; nessuna run SDK locale |
| Gate applicativi | ❌ NON ESEGUITO in questo raccordo | Nessun risultato CI o documentale sostituisce i gate e le prove del task canonico |

**Handoff corrente.** La PR di tracking segue la CI richiesta prima del merge normale. Il coordinatore TASK-146 conserva ownership di execution, review e tracking complessivi. I limiti di pubblicazione dei vecchi incarichi rimangono storici e non revocano questo mandato; nessuna nuova esecuzione di TASK-144 è aperta.

### Snapshot execution del 16 ottobre 2026, preservato

Execution locale conclusa, EXECUTION→REVIEW;accettazioneesternaBLOCKED. Il planning originale noncertificava unarisoluzione: valgono ora igate locali qui registrati e il relativo handoff. TASK-143resta sospeso con prove storiche intatte;nessunDONE.

### Execution — gate locali 2026-10-16T04:45:41Z

Candidata finale locale congelata20file: regressione Debug1328casi/1321PASS/0FAIL/7SKIP, assembleDebug PASS, assembleRelease PASS(unsigned), lint PASS con57warning non sulle linee aggiunte e0error; nessun warningKotlin emesso. Le209segnalazioniD8provengono dalla dipendenzaWeChat6.8.34nonmodificata, senza pretesa di confronto ratebaseline. XML/report/APK nuovi archiviati nel registro; APKstorico1510010… hashverificato fuoriapp/build, ricevutaoriginale intatta. Nessuna installazione o azione device.

Recovery/queue/date,4negativiWAIT e4Q01, SDKwire1POST/1invocazioneV6, fixturestoriche correction5→6 e baselineTASK004 sonoGREEN su questo freeze; review indipendente APPROVED_LOCAL_DELTA. Rimangono originali32FAIL regression01 e2FAIL regression02 con causafix/receipt, non cancellati. Dopo reviewSDK preservata condizione schemaheader identica all'SDK. La baselineTask004 è JVM/Robolectric e non prova UICompose/Espresso. Dettaglio baseline: DefaultInventoryRepositoryTest257PASS/0FAIL/1SKIPpreesistente; DatabaseViewModelTest61PASS; ExcelViewModelTest52PASS. Lo skip originale è conservato nel XML e non conteggiato come prova eseguita.

CIcandidata, runtime sulleappinstallate, TESTbidirezionale/offline/reopen, performance20k/40k30campioni e accessibilità/fisico restano NOT_RUN. Legacy esaurito senza failure tipizzata resta fail-closed: upgrade/liveness reale UNKNOWN. Config/WIP/HEAD/index e dati/sessioni conservati secondo manifest; controllofinale06PASSGit/5fileprotetti/39piniOS+Android,33/37preexistingimmutati e4documenti trackingaggiornati/preservati. Nessun DONE.

### Execution — assegnazione successiva 2026-10-16T02:15:45.420438+00:00

Execution ricevuta dopo il planning da coordinator01a14272; executor distinto dal planner. Baseline/WIP e risultati nel [registro canonico](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/EXECUTION/EXECUTION_LOG.md). Solo esperimenti sintetici e batch ammessi; review successiva indipendente. Nessuna modifica reale o distribuzione implicita.


### Handoff post-execution → REVIEW — 2026-10-16T06:01:45.021167+00:00

Gate locali PASS sul freeze di 20 file: 1.328 casi, 1.321 PASS, 0 FAIL e 7 SKIP; Debug PASS, Release PASS_UNSIGNED_BUILD_ONLY, lint Debug PASS con 57 warning/0 errori e Release vital skipped. La toolchain WIP Gradle9.6/AGP9.4.1/KSP2.3.6 è preservata e distinta da HEAD9.5.1/9.2.1/2.3.4. Nessun warning Kotlin; 209 D8 dalla dipendenza WeChat non modificata. Nessun finding lint sulle righe aggiunte, senza confronto quantitativo con una nuova baseline. [Handoff comune](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/EXECUTION/20261015-01/LOCAL_GATE_HANDOFF.md), [CA/T Android](/Users/minxiang/Desktop/iOSMerchandiseControl/docs/COORDINATION/MOBILE_SYNC_RECOVERY_OFFLINE_UX/EXECUTION/20261015-01/android-final-acceptance-boundary.md).

Review indipendente APPROVED_LOCAL_DELTA; originali FAIL/RED e sette skip conservati. APK storico1510010… e receipt verificati fuori app/build; APK nuovi archiviati separatamente. Nessuna installazione, azione device, reset o logout. CI sull'esatto SHA, configurazione integrata, Release firmata, upgrade/app TEST bidirezionale/offline/reopen, accessibilità fisica e benchmark con 30 campioni su 20k/40k sono NOT_RUN. Upgrade e liveness del legacy exhausted sono UNKNOWN.

Owner del prossimo passo: coordinator/reviewer-integrator. Validare patch e WIP, assegnare pubblicazione/CI e poi installazione/fixture TEST, preservando dati, sessioni e coda. Il mandato locale esclude commit/push/installazione/live write/deploy; l'accettazione comune resta BLOCKED, nessun DONE.


### Handoff integrazione Git — 2026-10-16 UTC

Il responsabile di integrazione riprende il mandato umano di consolidamento e il §8 del mandato mobile: commit/push normali, review e merge dopo gate verdi. Il limite no-commit/no-push della precedente execution locale resta riferito a quell’incarico; non viene rimosso dalla baseline originale. Stato prodotto ancora **BLOCKED / REVIEW**, nessun DONE o acceptance runtime.

Selezione: soli file prodotto/test del freeze finale, tracking pertinente e ricevute testuali esplicitamente selezionate. Configurazioni WIP preesistenti escluse e copiate in backup privato verificato; nessun loro valore o binario pubblicato. Le prove locali mantengono la propria configurazione WIP e non vengono attribuite per equivalenza al nuovo commit. La configurazione pubblicata resta quella già in HEAD.

Riuso del branch remoto di integrazione già esistente, senza creare branch/worktree; PR normale e CI sull’esatto SHA con configurazione HEAD prima del merge. Gate richiesti per la qualifica CI: Android assembleDebug/lint/full unit; iOS Debug/full unit e UI/Analyze/scan. Release con i pin HEAD, pacchetto dispositivo, installazione preservativa, legacy reale, TEST, prestazioni e causa storica iOS A restano gate distinti, non promossi da questa fase. Nessuna installazione, live write, logout/reset, migrazione, deploy, dipendenza o accesso persistente introdotto.

Il risultato conclusivo con SHA/PR/CI e prova di preservazione viene consegnato fuori dai repository prodotto nel dossier Ecosistema `evidence/mobile-sync-integration-20261016/`, senza aggiungere commit sul vecchio branch dopo il merge. I riferimenti raw/local-only delle evidenze sono dichiarati nell’indice di pubblicazione del dossier canonico.

### Execution — 15 dicembre 2026 · raccordo iOS TASK‑146

Sul backend Supabase locale con schema reale, la prima creazione Android di un prodotto con `shop_id` ha pubblicato prodotto, prezzo ed eventi, poi il reader ha ricevuto SQLSTATE 55000. La composizione del catalogo cambia da `legacy_owner_bridge` a `authorized_shop_plus_legacy` e la vecchia chiave di scope scade. Il preflight riconosce la risposta specifica della pagina eventi. Un checkpoint autorizzato conferma l'ampliamento con identità di account, dispositivo, negozio, mapping legacy e cronologia invariata. Il repository scrive il journal conservativo nello stesso scope mantenendo cursore e generazione. Le normali guardie di recovery e gli errori HTTP generici conservano il comportamento esistente.

Il test `Task146LocalSupabaseDeviceTest` usa il runner neutro, Auth Email reale e un Room isolato. Compilare Debug e instrumentation con `-PmobileSyncPerformance=true`. Sul solo emulatore di prova con rete loopback, trasferire in `files/task146-supabase-<runId>.json` un input privato della fixture locale con `url`, `anonKey`, `email`, `password`, `owner`, `shop`, `foreignShop`, `seedBarcode`, `seedPrice` e `seedQuantity`. Usare `task146LocalSupabase=true` e `task146RunId=<runId>`. Il test rimuove l'input dopo la lettura. `task146ExpectScopeWidening=true` richiede un tenant sintetico con catalogo inizialmente legacy e prova attivazione conservativa, ACK, replay no-op e readback; `task146ReadOnly=true` con oggetto `peer` (barcode, name, price e quantity attesi) verifica il prodotto dell'altro client in Room.

Build Debug e APK instrumentation PASS, 36 test wire e 13 test Room del preflight PASS. Prova di transizione con Auth, RLS e checkpoint reali su emulatore API 35 PASS. La prova del provider ordinario, della liveness dello scheduler app e dei dispositivi fisici conserva i suoi criteri dedicati nel coordinamento TASK‑146.

### Execution TASK-144 · 25 dicembre 2026 UTC · Coordinamento TASK-146

Un aggiornamento automatico del prodotto richiede identità, negozio e revisione. Il client persiste ID e contenuto dell'operazione prima della richiesta. Su un backend senza il nuovo contratto l'intento resta locale. La ricevuta del server distingue una modifica accettata da una proposta obsoleta. La decisione rimane consultabile. Gli editor possono affiancare allo storico tradizionale le ulteriori variazioni accettate nello stesso secondo. Queste ultime dipendono dalla lettura del registro aggiuntivo e dalla sua cache privata per l'uso offline. L'esportazione legacy conserva la precisione al secondo.

La versione Room 23 mantiene le code e lo storico. Niente downgrade distruttivo. Se è necessario ritirare la modifica, conservare il database, usare un client compatibile con le code e la versione 23, verificare gli esiti in sospeso e mantenere le ricevute server. Durante il recupero nello stesso negozio la preparazione in piccoli lotti è riservata a dati fisicamente equivalenti senza intenti. Una mutazione concorrente invalida la prova. La pubblicazione resta transazionale.

Verifiche locali prima del congelamento. Su emulatore API 35 l'attivazione riprodotta oltre 21 s ha rispettato il limite di 300 ms in 30 campioni dopo il riscaldamento. Otto prove mirate coprono anche interruzione, riapertura e concorrenza. I test su disco coprono l'aggiornamento dalla 22 e la riapertura della 23 popolata. In TEST, due variazioni accettate nello stesso secondo, ripetizione dopo risposta persa e salvataggio offline con codice a zeri iniziali. Estese le prove di repository, import, editor e ambito. Il test di rifiuto del vincolo usa ora una scrittura condizionale perché l'adattatore rifiuta le richieste prive di versione prima di usare la rete. Runner T14 in commit separato. Matrice di chiusura e limiti di avvio nel rapporto comune TASK-146. La prova fisica resta distinta.

### Fix TASK-144 · 25 dicembre 2026 UTC · Cambio negozio, revoca e prezzi

Le prove strumentali hanno riprodotto due timeout di diniego, l'avviso prezzi scomparso in Opzioni e la perdita di una bozza dopo A → B → A. La mancanza di identità locale ora impedisce di mantenere il permesso precedente a fronte di un diniego corrente. L'ultimo avviso sui prezzi rimane datato e distinto dallo stato attivo, soltanto nella stessa autorizzazione. Una bozza dell'editor rimane in memoria per una sola riga invariata nello stesso archivio e ambito. Non vengono conservati permessi o richieste di scrittura. Il cambio di archivio confermato, la disconnessione o l'annullamento eliminano la possibilità di ripresa.

Il test del cambio negozio ora restituisce Unit a JUnit, fornisce il registro dei risultati dell'Activity e verifica la schermata protetta del Database. Il selettore precedente per il blocco globale non esiste più. Il selettore di file può restare utilizzabile. Restano le asserzioni di isolamento, integrità, sostituzione e ripristino del testo. Passati i tre casi di cambio negozio, le tre prove di sicurezza dell'archivio e il dettaglio prezzi dopo il rimontaggio di Opzioni. Passati 280 casi JVM mirati su applicazione, ambito, sincronizzazione e modelli della vista. La conservazione del testo non copre la terminazione del processo né equivale a un salvataggio.

### Fix TASK-144 · 25 dicembre 2026 UTC · Attivazione dopo modifiche locali

Con 33 salvataggi nel Database il cambio di generazione tratteneva il writer per 2.359 ms pur avendo la stessa base remota. Il percorso preparato ammette ora fino a 64 prime revisioni non inviate, una per prodotto, con identità, campi, versione, stato fisico e provenienza verificati. Il ledger viene rivalidato e trasferito nello stesso commit della nuova baseline. Restano nel percorso completo le basi non dimostrate, le relazioni modificate, le decisioni, gli invii pendenti e gli altri casi non equivalenti.

Su API 35 il primo riscontro è di 31,7 ms con tutti i 33 intenti conservati. La prova verifica ogni revisione dopo l'attivazione e confronta separatamente valore esatto ed etichetta dell'editor. Durante la sospensione della finestra i callback tardivi non possono più ridurre la selezione a un cursore. La prova ora accerta l'intervallo anche prima della sospensione.
