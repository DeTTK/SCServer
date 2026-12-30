package szserver.net;

import java.util.List;

/**
 * Service NPCs of the bases: mechanic, researcher, auctioneer, courier, quest giver. They are listed with the traders
 * (living-world.json "traders") under one of these ids instead of a trader config id.
 */
enum Services {
    REPAIR("service_repairman","workbench","techtrader","npc_repairer_sounds","Механик",
        List.of("Показывай, что сломал. Соберу обратно, если заплатишь.","Опять клинит? Клади на верстак, посмотрим.","Ствол без ухода долго не живёт. Давай сюда.")),
    RESEARCH("service_researcher","researcher","researcher","npc_researcher_sounds","Исследователь",
        List.of("Принёс образец? Прибор свободен, сейчас посмотрим.","Любопытно, что ты нашёл на этот раз. Показывай.","Только не доставай артефакт голыми руками. Клади в контейнер.")),
    AUCTION("service_auctioneer","auctioneer","auctioneer","npc_auctioneer_sounds","Аукционист",
        List.of("Торги сегодня вялые: в Зоне кроме тебя никто не торгует.","Лоты смотришь или свой выставить хочешь?")),
    MAIL("service_postman","postman","mail","npc_deliveryman_sounds","Курьер",
        List.of("Посылки, письма, деньги. Всё доставляю, лишних вопросов не задаю.","Письма читай в меню паузы, а вложения отдаю только здесь, на базе.")),
    /** NPCs that only talk and give quests (NpcQuests). */
    QUEST("service_quest","guide","quest_supplier","","Сталкер",
        List.of("Садись, поговорим.","А, это ты. Ну, чего хотел?","Живой? Уже хорошо.")),
    /** People of a base without a trade or a quest: no map icon, and no F prompt without a conversation. */
    PERSON("service_person","none","quest_supplier","","Сталкер",
        List.of("Чего тебе?","Не мешай.")),
    /** Winter event (Deliveries): the courier beside the New Year tree and the Frost Fighters who take his packs. */
    DELIVERY("service_delivery","contract_supplier","contract_supplier","","Поставщик контрактов",List.of("Посылок сейчас нет.")),
    RECEIVER("service_receiver","none","quest_supplier","","Морозоборец",List.of("Холодно сегодня.")),
    CONTRACTS("service_contracts","contract_supplier","contract_supplier","npc_postman_sounds","Поставщик контрактов",
        List.of("Вожу грузы между базами. Рюкзаков на доставку сейчас нет. Охота и поиски висят на доске объявлений."));

    final String id,role,icon,voice,title;final List<String> greetings;
    Services(String id,String role,String icon,String voice,String title,List<String> greetings){this.id=id;this.role=role;this.icon=icon;this.voice=voice;this.title=title;this.greetings=greetings;}

    /** Service for a "trader" id, or null for a real trader. */
    static Services of(String trader){if(trader!=null&&trader.startsWith("service_"))for(var s:values())if(s.id.equals(trader))return s;return null;}
    /** Role name of the NPC profile. */
    static String role(String trader){var s=of(trader);return s==null?"trader":s.role;}
    String greeting(){return greetings.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(greetings.size()));}
}
