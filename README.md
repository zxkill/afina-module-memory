# Память для Афины

Модуль личной памяти Афины. Выполняет поиск, извлекает факты из диалогов и управляет карточками памяти. С 0.5.0 ведёт зашифрованную хронологию событий, решения и опыт, объяснимые оценки Афины и два вечерних дневника («Моя история» и «Дневник Афины»). Данные хранятся в зашифрованном хранилище Афины.

Установка доступна через «Возможности → Каталог модулей» в Афине Core 0.6.19 и новее (для 0.5.0 рекомендуется ядро 0.7.29+ с `recentMessageRecords`; на старом ядре работает fallback на `recentMessages`). GitHub Release содержит `module.zip` с DEX-кодом и подписанным манифестом. Исходный `manifest.json` содержит метаданные сборки.

Новые инструменты 0.5.0: `memory_timeline`, `memory_review`, `memory_diary`, `memory_decisions`, `memory_experience_log`, `memory_opinion`, `memory_opinion_update`, `memory_episode_control`, `memory_forget_episode`; редактор фактов (`memory_items`/`memory_add`/`memory_edit`/`memory_delete`) сохранён. Исключение разговора, пауза и скрытие дневника, исправление/удаление эпизода и политики облака работают через инструменты модуля.

[Как собрать модуль](https://github.com/zxkill/afina-core/blob/main/docs/INTEGRATIONS.md)

[Полный контракт разработки модулей](https://github.com/zxkill/afina-core/blob/main/docs/MODULE_CONTRACT.md)

## Редактор Android

Клиент 1.9.1 обращается к `memory:memory_items` с `query` и `offset` и получает
до 20 личных фактов и необязательный `nextOffset`. `memory_add` создаёт отдельную
запись. Для `memory_edit` и `memory_delete` нужны ID, версия, подтверждение и
токен после повторной проверки PIN. При конфликте обновите список.
Все четыре инструмента требуют прямого вызова из клиента.

Для проверки с локальным DEX сначала соберите `build/dex/classes.dex`.
В соседнем репозитории из `afina-core/source/android` выполните

```powershell
.\gradlew.bat -I ../../../afina-module-memory/scripts/editor-test.gradle :app:connectedE2eAndroidTest
```

Сценарий загружает локальный DEX только в тестовом пакете и проверяет
права владельца, изменение версии, удаление, поиск и переход между страницами.
Проверка подписи релизного архива выполняется отдельно.
