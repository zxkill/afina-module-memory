# AGENTS.md — afina-module-memory

Модуль памяти AFINA Core. Полностью владеет личными фактами, профилем,
проектами, политиками облака и **построением контекста для LLM**.

## Что важно

- `manifest.json`: id `memory`, version `0.5.0`, `minServerVersion` `0.6.19`,
  `requiresUser: true`, entryPoint `dev.afina.modules.memory.EntryPoint`.
  У инструментов есть `title` для панели и промпта.
- Своя SQLite-база `afina-memory-v3.db`. Таблицы памяти в `CoreStore` ядра
  удалены; миграции старых данных нет — это осознанное решение.
- `MemoryExtension.context(request, purpose, maxChars)` — единственный путь
  контекста LLM. Ядро передаёт `CoreRequest`, модуль сам проверяет владельца,
  политики `NORMAL`/`DIALOGUE`/`PROJECT`, `contextAllowed`/`cloudAllowed`,
  `SECRET`, opt-out и чувствительность. Не переносить эту логику в ядро.
- `MemoryExtension.search(...)` — поиск; `MemoryView` в ядре — только обёртка.
- `memory_profile` сначала показывает `profile_attributes`; если их нет —
  активные факты из `memory_records` (до 10, без `SECRET`). Не удаляй fallback
  без замены: именно он отвечает на «что ты помнишь обо мне».
- Триггеры: `memory.profile`, `memory.project`, `memory.why`,
  `memory.review.week`, `memory.opinion.evolution`, `memory.timeline`,
  `memory.decisions`, `memory.diary`. Фразы только в манифесте, не в
  `IntentRouter` ядра.
- Инструменты: `memory_items`, `memory_add`, `memory_edit`, `memory_delete`,
  `memory_search`, `memory_write`, `memory_remember`, `memory_forget`,
  `memory_profile`, `memory_project`, `memory_why`, `memory_optout`,
  `memory_correct`, `memory_timeline`, `memory_review`, `memory_diary`,
  `memory_decisions`, `memory_experience_log`, `memory_opinion`,
  `memory_opinion_update`, `memory_episode_control`, `memory_forget_episode`.
- Хронология AFINA-002 хранится одним зашифрованным JSON-документом
  `ChronicleState` на пользователя в таблице `memory_chronicle` (миграция БД
  v1→v2 аддитивная, существующие таблицы и политики сохраняются).
  `ChronicleService` — чистая доменная логика; `EntryPoint` связывает её с
  репозиторием, очередью `memory.diary`, политиками облака и opt-out.
- SDK: `MemoryExtractionService` использует `ModuleData.recentMessageRecords`
  (стабильные id/время) с fallback на `recentMessages` для старых ядер.
- Редактор (`memory_items`/`memory_add`/`memory_edit`/`memory_delete`) доступен
  только при прямом вызове из авторизованного клиента (`client.direct`), не из
  LLM. Изменение и удаление требуют версию записи, подтверждение и
  `AuthLevel.STRONG` (повторную проверку PIN); при конфликте версий верни
  `record_changed`. Не логируй содержимое фактов.
- Извлечение из диалога — `MemoryExtractionService` + worker; LLM-провайдер
  может быть недоступен (503), тогда работает локальный extractor. Прямой
  `memory_remember` применяет факт сразу, без очереди.

## Документация

1. `README.md` этого репозитория.
2. `afina-core/docs/MODULE_CONTRACT.md` — полный контракт разработки модулей.
3. `afina-core/docs/INTEGRATIONS.md` — каталог, установка, подпись.
4. `afina-core/docs/CORE_INDEPENDENCE.md` — границы памяти и ядра.
5. `afina-core/source/android/app/src/main/java/dev/afina/core/integrations/ModuleCode.kt`
   — актуальный контракт `MemoryExtension`.

## Сборка

```powershell
cd C:\Projects\AI_Jarvis\afina-core
cd source\android; .\gradlew.bat --no-daemon :app:assembleDebug; cd ..\..
.\source\android\gradlew.bat --no-daemon -p scripts/module-build `
  -PmoduleDir=..\afina-module-memory `
  -PcoreSdk=source\android\app\build\intermediates\compile_app_classes_jar\debug\bundleDebugClassesToCompileJar\classes.jar `
  -PbuildToolsVersion=37.0.0 moduleDex
```

DEX: `build/dex/classes.dex`. Модуль использует ONNX Runtime (эмбеддинги), это
уже учтено в `scripts/module-build/build.gradle.kts`.

## Подпись и релиз

```powershell
cd C:\Projects\AI_Jarvis\afina-core
$env:AFINA_MODULE_KEY_PASSWORD=(Get-Content ..\secrets\afina-module-signing-2026.password.txt -Raw).Trim()
python scripts/package_module.py ..\afina-module-memory --key ..\secrets\afina-module-signing-2026.pem
```

1. Подними `version` в `manifest.json`; `minServerVersion` — только если нужен
   новый метод SDK.
2. Собери DEX, подпиши, проверь `build/release/manifest.json`.
3. Коммит, тег `v<version>`, пуш `main` и тега.
4. GitHub Release: `manifest.json`, `manifest.sig`, `module.zip`.
5. Обнови `afina-core/modules/registry.json` и запушь `main` — это обновление
   только данных каталога, без поднятия версии и пересборки ядра. Встроенный
   `assets/registry.json` — офлайн-fallback.

## Проверка

- Установи модуль через каталог панели или
  `POST /v1/integrations/catalog/memory/install`.
- Текстом: `запомни, что меня зовут Алексей` → `memory_remember`; затем
  `что ты помнишь обо мне` → `memory_profile` и факт в ответе.
- Контекст LLM: в logcat должно быть `AfinaMemory: context items=N ...` без
  содержимого. Если `items=0`, проверь политики и наличие активных записей.
- Голосом память доступна только распознанному владельцу: синтетический/TTS-
  голос даёт `identity=UNKNOWN` и «Недостаточно прав» — это правильно.
- После тестов удаляй тестовые факты через `memory_forget`, чтобы не засорять
  память владельца.
