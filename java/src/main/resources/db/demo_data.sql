INSERT INTO arena (name, capacity, prep_min)
SELECT demo.name, demo.capacity, 10
FROM (VALUES ('Демо-площадка 1', 6), ('Демо-площадка 2', 4)) AS demo (name, capacity)
WHERE NOT EXISTS (SELECT 1 FROM arena WHERE arena.name = demo.name)
ORDER BY demo.name;

INSERT INTO game (title, min_players, max_players)
VALUES ('Демо-игра', 2, 6) ON CONFLICT (title) DO NOTHING;

INSERT INTO tariff (game_id, name, duration_min, price_per_player_kopecks, prepayment_required)
SELECT game.game_id, demo.name, demo.duration_min, demo.price, demo.prepayment_required
FROM game CROSS JOIN (VALUES ('Демо 60 минут', 60, 50000, FALSE), ('Демо 45 минут с предоплатой', 45, 40000, TRUE))
AS demo (name, duration_min, price, prepayment_required)
WHERE game.title = 'Демо-игра' AND NOT EXISTS (
    SELECT 1 FROM tariff WHERE tariff.game_id = game.game_id AND tariff.name = demo.name
)
ORDER BY demo.duration_min DESC;

INSERT INTO equipment_set (arena_id, inventory_code, kind)
SELECT arena_id, format('DEMO-%s-%s', arena_id, number), 'HEADSET'
FROM arena CROSS JOIN LATERAL generate_series(1, arena.capacity) AS number
WHERE name IN ('Демо-площадка 1', 'Демо-площадка 2')
ORDER BY arena_id, number
ON CONFLICT (inventory_code) DO NOTHING;

INSERT INTO client (full_name, phone, created_at)
VALUES ('Демонстрационный клиент', '+70000000001', CURRENT_TIMESTAMP)
ON CONFLICT (phone) DO NOTHING;
