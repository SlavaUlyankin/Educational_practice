# Java-приложение VR-арены

`ArenaConsole` запускает отдельную команду и работает с PostgreSQL через pgJDBC. Есть проверка слота и альтернативы, создание, перенос, отмена и неявка, старт с выдачей, контроль времени, неисправность и замена, завершение, возврат, обслуживание, расписание и журналы. Указанная при оформлении предоплата хранится как учтённая сумма. Платёж проводится отдельно по правилам точки.

## PostgreSQL и запуск

Для рабочей версии нужны JDK 17 или новее, Maven и доступный сервер PostgreSQL с модулем `btree_gist`. Физическая модель проверена на PostgreSQL 18.4. Первый запуск Maven требует доступа к Maven Central. Для всех команд и тестовых сценариев достаточно компьютера с PostgreSQL и консолью, VR-гарнитура не требуется.

Создайте отдельную базу и роль, например под административной учётной записью. Если утилиты PostgreSQL отсутствуют в PATH, используйте полный путь из каталога `bin` установленного PostgreSQL.

```powershell
createuser -h localhost -U postgres --pwprompt vr_arena
createdb -h localhost -U postgres -O vr_arena vr_arena
psql -h localhost -U postgres -d vr_arena -c 'CREATE EXTENSION IF NOT EXISTS btree_gist WITH SCHEMA public;'
```

Из каталога `java/` задайте подключение в текущей сессии PowerShell 7. `VR_ARENA_DB_PASSWORD` должен содержать пароль созданной роли. Если сервер использует другой адрес или порт, укажите его в URL. Пароль вводится в текущую сессию PowerShell и не хранится в исходниках.

```powershell
$env:VR_ARENA_DB_URL = 'jdbc:postgresql://localhost:5432/vr_arena'
$env:VR_ARENA_DB_USER = 'vr_arena'
$env:VR_ARENA_DB_PASSWORD = Read-Host -MaskInput 'Пароль роли vr_arena'
mvn -B package dependency:copy-dependencies '-DincludeScope=runtime'
function Invoke-VrArena {
    java '-Dfile.encoding=UTF-8' '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp 'target/classes;target/dependency/*' ru.mirea.vrarena.ArenaConsole @args
}
Invoke-VrArena init
Invoke-VrArena demo-data
Invoke-VrArena help
Invoke-VrArena catalog
```

`init` записывает версию схемы и безопасен при повторном запуске. `demo-data` добавляет демонстрационные справочники без дублирования и без перезаписи существующих справочных значений. Для подготовки своих справочников можно вставить необходимые строки в `arena`, `game`, `tariff` и `equipment_set` через SQL по [физической схеме](src/main/resources/db/001_initial.sql). Клиента можно зарегистрировать через `Invoke-VrArena client 'Учебный клиент' '+70000000002'`. Свои данные вводите с идентификаторами из `catalog`.

### Сквозной сценарий

Укажите время в будущем по Москве и используйте ID из вывода команд. В примере `1` для клиента, игры, тарифа и площадки соответствует чистой базе с демонстрационными данными.

```powershell
$moscow = [TimeZoneInfo]::FindSystemTimeZoneById('Russian Standard Time')
$slot = [TimeZoneInfo]::ConvertTime([DateTimeOffset]::UtcNow.AddMinutes(2), $moscow).ToString('yyyy-MM-ddTHH:mm:ss')
Invoke-VrArena check 1 1 1 $slot 2
Invoke-VrArena book 1 1 1 1 $slot 2 0
Invoke-VrArena booking 1
Invoke-VrArena check 1 1 1 $slot 2
```

Следующий вызов `start` выполните в первые 15 минут от начала слота. На чистых данных будут выданы комплекты 1 и 2. При работе с существующими данными возьмите ID из `start` и сверяйте фактические выдачи через `issues`.

```powershell
Invoke-VrArena start 1
Invoke-VrArena time 1
Invoke-VrArena replace 1 1
Invoke-VrArena finish 1
Invoke-VrArena issues 1
Invoke-VrArena return 1 '2=ok' '3=damaged'
Invoke-VrArena status 2 SERVICING 'Зарядка'
Invoke-VrArena status 2 AVAILABLE 'Обслуживание завершено'
Invoke-VrArena schedule 1 $slot.Substring(0, 10)
Invoke-VrArena report 1
Invoke-VrArena booking-history 1
Invoke-VrArena equipment-history 2
```

Каждая команда запускает новый процесс Java. После `book` команда `booking` должна увидеть сохранённую бронь и два зарезервированных комплекта, а после `return` команда `issues` — завершённые выдачи. В приведённом сценарии три закрытые выдачи включают один неисправный комплект, снятый при замене. Чтобы проверить сохранение после перезапуска PostgreSQL, повторите `schedule`, `report` и `issues` после повторного запуска того же экземпляра. У брони и сеанса ожидается `COMPLETED`.

Проверка напрямую с ролью приложения:

```powershell
psql -h localhost -U vr_arena -d vr_arena -W -c 'SELECT b.booking_id, b.status AS booking_status, s.session_id, s.status AS session_status, (SELECT count(*) FROM session_equipment i WHERE i.session_id = s.session_id AND i.returned_at IS NOT NULL) AS closed_issues FROM booking b JOIN session s USING (booking_id) ORDER BY b.booking_id;'
```

`move` и `cancel` доступны до начала слота. `no-show` доступна после 15 минут ожидания для подтверждённой брони без сеанса. Для режима с обязательной предоплатой выберите соответствующий тариф и укажите фактически внесённую положительную сумму.

## Проверки

- `mvn test` запускает проверки логики Java. Для включения [интеграционного прогона PostgreSQL](src/test/java/ru/mirea/vrarena/PostgresWorkflowTest.java) задайте `VR_ARENA_TEST_DB_URL` для отдельной тестовой базы. Для неё используются `VR_ARENA_DB_USER` и `VR_ARENA_DB_PASSWORD`. Тесты создают и удаляют собственные временные схемы.
- Из корня репозитория `python -m unittest discover -v` и `python run_cases.py` проверяют процедурный прототип. Для проверок SQL-схемы задайте `VR_ARENA_TEST_POSTGRES=1`, данные подключения `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER` и аутентификацию для `psql`. При необходимости задайте `VR_ARENA_PSQL` абсолютным путём к `psql`. Команда `python -m unittest -v tests.test_postgres_schema` прогоняет проверки схемы в отдельной тестовой базе.

## IntelliJ IDEA и демонстрация прототипа

1. Установите JDK 17, если он отсутствует. В PowerShell: `winget install EclipseAdoptium.Temurin.17.JDK`.
2. В IntelliJ IDEA выберите **File → Open** и откройте папку `java` этого репозитория. Дождитесь загрузки Maven-проекта и зависимостей. При первом запуске необходим доступ к Maven Central.
3. Откройте **File → Project Structure → Project** и выберите установленный JDK 17 в **SDK**. Уровень языка и целевая версия проекта задаются файлом `pom.xml`.
4. На панели Maven выполните **Lifecycle → test**. Альтернативно откройте `src/test/java/ru/mirea/vrarena/ArenaServicesTest.java` и запустите тесты зелёной стрелкой у класса.
5. Для рабочего входа откройте `src/main/java/ru/mirea/vrarena/ArenaConsole.java` и настройте Run Configuration с переменными подключения и аргументами команды. Для демонстрации главы 3 запустите `Demo.java`. В окне Run появятся результаты моделирования в памяти.

Отдельная установка Maven не обязательна: IntelliJ IDEA использует встроенный Maven. Если используете терминал, установите Maven и добавьте его в PATH; `java -version` должен показывать JDK 17 или более новый JDK с поддержкой компиляции в Java 17.

## Командная строка для прототипа

Из каталога `java`:

```powershell
mvn -q test
java '-Dfile.encoding=UTF-8' '-Dstdout.encoding=UTF-8' -cp target/classes ru.mirea.vrarena.Demo
```

`mvn test` компилирует основной код и тесты перед запуском тестов. Для повторяемых проверок сервисы принимают `java.time.Clock`; демо использует фиксированные моменты времени. Алгоритм проверки слота фильтрует брони и комплекты по площадке. Дополнительно по сравнению с Python-прототипом Java проверяет активность площадки и её вместимость.

Среда и результаты отдельных проверок зафиксированы в [итоговом прогоне](../docs/этап5_шаг4.md#повторный-прогон).

После разбора рецензии проверка слота учитывает только оборудование с текущим статусом `AVAILABLE`: будущий статус оборудования и резервирование не прогнозируются. Сеанс создаётся с конкретной бронью (`new Session(id, booking)`); площадка для выдачи берётся из него. Результат `replace` показывает, записана ли неисправность и найден ли резерв. `finish` возвращает фактическое время и превышение, а `cancel` — сумму записанной предоплаты для ручного решения, не выполняя платёж. Перенос на прежние время и площадку не создаёт запись истории.
