#!/usr/bin/env python3
"""Генератор синтетических демо-данных data/ (только стандартная библиотека).

Зачем: исходных docx хакатона (Хакатон/) в репозитории нет, а без data/ агент на реальном запуске отвечает
«клиент не найден». Скрипт строит полностью синтетический набор в формате ответов API банка (CLAUDE.md §6)
и воспроизводит известные расхождения исходных данных (PLAN.md §6), на которых построена объяснимость:
  - УНП ООО «АСТРА»: 200000107 в справочнике, 200000100 в документах;
  - счёт плательщика в документах клиента 2000000020 (BY69…) не из его профиля;
  - IBAN с неверной контрольной суммой (mod 97): основные счета клиента 2000000020 и счёт УП «БЕЛТЕХСЕРВИС».
Когда ML перенесёт настоящие данные из docx (ML-1), этот набор заменяется.

Запуск из корня репозитория:  python3 -I ml/tools/build_demo_data.py [--out data]
Повторный запуск даёт тот же результат (никакой случайности, дата «сегодня» не используется).
"""
import argparse
import json
from pathlib import Path


def iban(bank: str, body: str) -> str:
    """Валидный белорусский IBAN: BY + контрольные цифры + 4 буквы банка + 20 символов (итого 28)."""
    assert len(bank) == 4 and len(body) == 20, (bank, body)
    raw = bank + body + "BY00"
    digits = "".join(str(int(ch, 36)) for ch in raw)
    check = 98 - int(digits) % 97
    return f"BY{check:02d}{bank}{body}"


def iban_ok(value: str) -> bool:
    s = value[4:] + value[:4]
    return int("".join(str(int(ch, 36)) for ch in s)) % 97 == 1


# --- счета из PLAN.md §6 (невалидные mod 97 — так в исходных данных, не исправляем)
ACC_20_MAIN = "BY02BPSB30121962750139330010"
ACC_20_SECOND = "BY03BPSB30121692710539330020"
ACC_20_IN_DOCS = "BY69BPSB30121159460179330000"
ACC_BELTECH_BROKEN = "BY86AKBB30120000012340000000"

BANKS = {
    "BPSB": ("ОАО «Сбер Банк»", "BPSBBY2X"),
    "AKBB": ("ОАО «АСБ Беларусбанк»", "AKBBBY2X"),
    "PJCB": ("ОАО «Приорбанк»", "PJCBBY2X"),
    "ALFA": ("ЗАО «Альфа-Банк»", "ALFABY2X"),
}

STATUSES = {
    17001: ("Черновик", "InProgress", "#9B9B9B"),
    17010: ("Готов к подписанию", "InProgress", "#F5A623"),
    17020: ("Принят банком", "InProgress", "#2B7DE9"),
    17041: ("Исполнен", "Success", "#21A19A"),
    17050: ("Отклонен", "Error", "#D0021B"),
}


def cp(cid, name, unp, account, bank_code):
    bank, bic = BANKS[bank_code]
    return {"counterparty_id": cid, "name": name, "unp": unp, "account": account, "bank": bank, "bic": bic}


# ---------------------------------------------------------------- клиенты
CLIENTS = [
    {
        "id": 2000000020, "name": "ИП Демидович Сергей Иванович", "unp": "191234561",
        "accounts": [ACC_20_MAIN, ACC_20_SECOND],
        "address": "г. Минск, ул. Синтетическая, д. 1, оф. 10", "region": "г. Минск", "zip": "220000",
        "chief": "Демидович Сергей Иванович", "phone": "+375290000020",
    },
    {
        "id": 2000000021, "name": "ИП Лапицкая Ольга Викторовна", "unp": "191234572",
        "accounts": ["BY02BPSB30121962750139330011", iban("BPSB", "30120000000000210001")],
        "address": "г. Гродно, ул. Тестовая, д. 5", "region": "Гродненская обл.", "zip": "230000",
        "chief": "Лапицкая Ольга Викторовна", "phone": "+375290000021",
    },
    {
        "id": 2000000022, "name": "ИП Жук Павел Андреевич", "unp": "191234583",
        "accounts": [iban("BPSB", "30120000000000220001")],
        "address": "г. Брест, пр-т Условный, д. 12", "region": "Брестская обл.", "zip": "224000",
        "chief": "Жук Павел Андреевич", "phone": "+375290000022",
    },
    {
        "id": 2000000030, "name": "ООО «Северный ветер»", "unp": "291234594",
        "accounts": [iban("BPSB", "30120000000000300001"), iban("BPSB", "30120000000000300840")],
        "address": "г. Витебск, ул. Примерная, д. 3", "region": "Витебская обл.", "zip": "210000",
        "chief": "Карпович Игорь Николаевич", "phone": "+375290000030",
    },
    {
        "id": 2000000031, "name": "ИП Савицкая Анна Олеговна", "unp": "191234605",
        "accounts": [iban("BPSB", "30120000000000310001")],
        "address": "г. Гомель, ул. Модельная, д. 7", "region": "Гомельская обл.", "zip": "246000",
        "chief": "Савицкая Анна Олеговна", "phone": "+375290000031",
    },
    {
        "id": 2000000032, "name": "ИП Мороз Денис Сергеевич", "unp": "191234616",
        "accounts": [iban("BPSB", "30120000000000320001")],
        "address": "г. Могилёв, ул. Демонстрационная, д. 9", "region": "Могилёвская обл.", "zip": "212000",
        "chief": "Мороз Денис Сергеевич", "phone": "+375290000032",
    },
]

# остатки; счёт …0840 у ООО «Северный ветер» — в USD (агент не предлагает его для платежа в BYN)
BALANCES = {
    ACC_20_MAIN: (2000000020, "933", "BYN", "8750.40"),
    ACC_20_SECOND: (2000000020, "933", "BYN", "1210.00"),
    CLIENTS[1]["accounts"][0]: (2000000021, "933", "BYN", "5320.00"),
    CLIENTS[1]["accounts"][1]: (2000000021, "933", "BYN", "740.15"),
    CLIENTS[2]["accounts"][0]: (2000000022, "933", "BYN", "12800.00"),
    CLIENTS[3]["accounts"][0]: (2000000030, "933", "BYN", "45210.75"),
    CLIENTS[3]["accounts"][1]: (2000000030, "840", "USD", "3100.00"),
    CLIENTS[4]["accounts"][0]: (2000000031, "933", "BYN", "2300.00"),
    CLIENTS[5]["accounts"][0]: (2000000032, "933", "BYN", "980.60"),
}

ASTRA = cp("cp-20-1", "ООО «АСТРА»", "200000107", iban("BPSB", "30120000000000001071"), "BPSB")
BELTECH = cp("cp-20-2", "УП «БЕЛТЕХСЕРВИС»", "200000115", ACC_BELTECH_BROKEN, "AKBB")
GAMMA = cp("cp-20-3", "ЧУП «Гамма Офис»", "200000123", iban("PJCB", "30120000000000001231"), "PJCB")
DELTA = cp("cp-20-4", "ООО «Дельта Связь»", "200000131", iban("ALFA", "30120000000000001311"), "ALFA")
BETA = cp("cp-20-5", "ООО «Бета Логистик»", "200000149", iban("BPSB", "30120000000000001491"), "BPSB")

COUNTERPARTIES = {
    2000000020: [ASTRA, BELTECH, GAMMA, DELTA, BETA],
    2000000021: [cp("cp-21-1", "ООО «АСТРА»", "200000107", ASTRA["account"], "BPSB"),
                 cp("cp-21-2", "ЧУП «Сигма Принт»", "200000157", iban("PJCB", "30120000000000001571"), "PJCB")],
    2000000022: [cp("cp-22-1", "ООО «Омега Строй»", "200000165", iban("AKBB", "30120000000000001651"), "AKBB")],
    2000000030: [cp("cp-30-1", "ООО «Каппа Агро»", "200000173", iban("BPSB", "30120000000000001731"), "BPSB"),
                 cp("cp-30-2", "ООО «Дельта Связь»", "200000131", DELTA["account"], "ALFA")],
    2000000031: [cp("cp-31-1", "ЧУП «Гамма Офис»", "200000123", GAMMA["account"], "PJCB")],
    2000000032: [cp("cp-32-1", "ООО «Лямбда Трейд»", "200000181", iban("ALFA", "30120000000000001811"), "ALFA")],
}


def doc(doc_id, number, date, amount, payer_acc, payer_unp, c, purpose, status_id=17041, contragent_unp=None):
    """Платёжное поручение PAYDOCBY в формате CLAUDE.md §6.4. date — dd.MM.yyyy."""
    name, icon, color = STATUSES[status_id]
    attrs = [
        ("COMMON_COLUMNS_DOC_NUMBER", number),
        ("COMMON_COLUMNS_DOC_DATE", date),
        ("COMMON_COLUMNS_AMOUNT", amount),
        ("COMMON_COLUMNS_CUSTOMER_ACCOUNT", payer_acc),
        ("COMMON_COLUMNS_CUSTOMER_UNP", payer_unp),
        ("COMMON_COLUMNS_CUSTOMER_CURRENCY_CODE", "933"),
        ("COMMON_COLUMNS_CONTRAGENT", c["name"]),
        ("COMMON_COLUMNS_CONTRAGENT_IDENTIFICATION_NUMBER", contragent_unp or c["unp"]),
        ("COMMON_COLUMNS_CONTRAGENT_ACCOUNT", c["account"]),
        ("COMMON_COLUMNS_CONTRAGENT_BANK_BIC", c["bic"]),
        ("CONTRAGENT_BANK_NAME", c["bank"]),
        ("COMMON_COLUMNS_CONTRAGENT_BANK_COUNTRY_CODE", "112"),
        ("PAYMENT_PURPOSE", purpose),
        ("PAYMENT_TYPE", "1"),
        ("PAYMENT_URGENCY", "21"),
        ("CHARGES_TYPE", "1"),
        ("COMMON_COLUMNS_DOC_REFERENCE", f"REF{doc_id}"),
    ]
    if status_id in (17020, 17041, 17050):
        attrs.append(("COMMON_COLUMNS_DATE_RECEIVED", f"{date} 10:15:00"))
    if status_id == 17041:
        attrs.append(("COMMON_COLUMNS_DATE_EXECUTION", f"{date} 12:30:00"))
    return {
        "id": doc_id,
        "docType": "PAYDOCBY",
        "attributes": [{"enumName": k, "value": v} for k, v in attrs],
        "status": {"id": status_id, "name": name, "businessDescription": None, "iconName": icon, "statusColor": color},
        "customerCreatorId": 30700047,
        "postClientCreatorId": 1100000025,
        "serviceType": "MOBILE_CLIENT",
        "isFavorite": False,
    }


def documents():
    p20, u20 = ACC_20_IN_DOCS, "191234561"
    astra_doc_unp = "200000100"  # так в исходных документах (PLAN.md §6), в справочнике 200000107
    d20 = [
        doc(20095171, "2026091", "05.09.2026", "1200.00", p20, u20, GAMMA, "Арендная плата за сентябрь 2026 по договору аренды №7"),
        doc(20095172, "2026092", "10.09.2026", "4500.00", p20, u20, ASTRA, "Оплата по договору поставки №15 от 01.03.2026", contragent_unp=astra_doc_unp),
        doc(20095173, "2026093", "15.09.2026", "89.90", p20, u20, DELTA, "Услуги связи и интернет за сентябрь 2026"),
        doc(20095181, "2026101", "05.10.2026", "1200.00", p20, u20, GAMMA, "Арендная плата за октябрь 2026 по договору аренды №7"),
        doc(20095182, "2026102", "10.10.2026", "4800.00", p20, u20, ASTRA, "Оплата по договору поставки №15 от 01.03.2026", contragent_unp=astra_doc_unp),
        doc(20095183, "2026103", "15.10.2026", "89.90", p20, u20, DELTA, "Услуги связи и интернет за октябрь 2026"),
        doc(20095184, "2026104", "20.10.2026", "700.00", p20, u20, BELTECH, "Обслуживание кассового оборудования, октябрь 2026"),
        doc(20095189, "2026111", "05.11.2026", "1200.00", p20, u20, GAMMA, "Арендная плата за ноябрь 2026 по договору аренды №7"),
        doc(20095191, "2026112", "10.11.2026", "5000.00", p20, u20, ASTRA, "Оплата по договору поставки №15 от 01.03.2026", contragent_unp=astra_doc_unp),
        doc(20095192, "2026113", "15.11.2026", "89.90", p20, u20, DELTA, "Услуги связи и интернет за ноябрь 2026"),
        doc(20095193, "2026114", "25.11.2026", "350.00", p20, u20, BETA, "Оплата за доставку груза по счёту №118", status_id=17050),
        doc(20095194, "2026121", "01.12.2026", "1500.00", p20, u20, BETA, "Оплата за доставку груза по счёту №124", status_id=17020),
    ]
    c = {x["id"]: x for x in CLIENTS}
    cps = COUNTERPARTIES

    def simple(cid, base, rows):
        acc, unp = c[cid]["accounts"][0], c[cid]["unp"]
        return [doc(base + i, f"{cid % 100}{i:03d}", d, a, acc, unp, cps[cid][k], p) for i, (d, a, k, p) in enumerate(rows, 1)]

    return {
        2000000020: d20,
        2000000021: simple(2000000021, 20096100, [
            ("12.10.2026", "2100.00", 0, "Оплата по договору поставки №3"),
            ("12.11.2026", "2100.00", 0, "Оплата по договору поставки №3"),
            ("20.11.2026", "460.00", 1, "Печать рекламной продукции"),
        ]),
        2000000022: simple(2000000022, 20096200, [
            ("03.11.2026", "9800.00", 0, "Оплата строительных материалов по счёту №56"),
        ]),
        2000000030: simple(2000000030, 20096300, [
            ("08.10.2026", "15000.00", 0, "Оплата за сельхозпродукцию по договору №21"),
            ("08.11.2026", "16200.00", 0, "Оплата за сельхозпродукцию по договору №21"),
            ("15.11.2026", "149.00", 1, "Услуги связи за ноябрь 2026"),
        ]),
        2000000031: simple(2000000031, 20096400, [
            ("05.11.2026", "650.00", 0, "Арендная плата за ноябрь 2026"),
        ]),
        2000000032: [],  # у клиента нет документов: сценарий «пустой результат»
    }


def client_json(c):
    return {
        "id": c["id"], "name": c["name"],
        "branch": {"id": 700, "bic": "BPSBBY2X", "nameBic": "ОАО «Сбер Банк»"},
        "unp": c["unp"],
        "type": ({"id": 2, "nameShort": "ЮЛ", "description": "Юридическое лицо"} if c["name"].startswith("ООО")
                 else {"id": 1, "nameShort": "ИП", "description": "Индивидуальный предприниматель"}),
        "lawAddress": {"address": c["address"], "country": "Беларусь", "region": c["region"], "zip": c["zip"]},
        "contacts": {"chiefName": c["chief"], "chiefPhone": c["phone"]},
        "accounts": c["accounts"],
    }


def write(path: Path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--out", default="data")
    out = Path(ap.parse_args().out)

    write(out / "clients.json", [client_json(c) for c in CLIENTS])
    write(out / "balances.json", [
        {"accountNumber": acc, "clientId": cid, "currency": {"code": code, "alphaCode": alpha}, "balance": bal}
        for acc, (cid, code, alpha, bal) in BALANCES.items()])
    write(out / "statuses.json", [
        {"id": sid, "name": n, "businessDescription": None, "iconName": i, "statusColor": col}
        for sid, (n, i, col) in STATUSES.items()])
    for cid, items in COUNTERPARTIES.items():
        write(out / "counterparties" / f"{cid}.json", items)
    for cid, items in documents().items():
        write(out / "documents" / f"{cid}.json", items)

    ibans = {a for c in CLIENTS for a in c["accounts"]} | {x["account"] for v in COUNTERPARTIES.values() for x in v}
    ibans.add(ACC_20_IN_DOCS)
    bad = sorted(a for a in ibans if not iban_ok(a))
    print(f"data/ собран в {out}: клиентов {len(CLIENTS)}, счетов с остатком {len(BALANCES)}, "
          f"IBAN всего {len(ibans)}, из них не проходят mod 97 (намеренно, PLAN.md §6): {len(bad)}")
    for a in bad:
        print("  ", a)


if __name__ == "__main__":
    main()
