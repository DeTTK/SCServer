package szserver.client;

import java.util.Map;
import szserver.net.InventoryPackets;

/** Explicit current-client aliases accepted by the active old gameplay handlers.
 * A dynamic envelope enters the same registered handler, including its bounds,
 * permissions, inventory admission and durable acknowledgements. */
public final class GameplayPacketAliases {
    public static final int WEAPON_MODULE=1221;
    public static final int STREAM_FIRE=1635;
    private static final Map<String,Integer> IDS=Map.ofEntries(
        Map.entry(AlliancePackets.JOIN,AlliancePackets.JOIN_ID),
        Map.entry(NativeAdminPackets.GIVE_CLASS,NativeAdminPackets.GIVE_ID),
        Map.entry(NativeAdminPackets.AMMO_CLASS,NativeAdminPackets.AMMO_ID),
        Map.entry(NativeAdminPackets.ADDRESS_CLASS,NativeAdminPackets.ADDRESS_ID),
        Map.entry(NativeAdminPackets.ECHO_CLASS,NativeAdminPackets.ECHO_ID),
        Map.entry(WorldItemPackets.DROP,WorldItemPackets.DROP_ID),
        Map.entry(WorldItemPackets.PICKUP,WorldItemPackets.PICKUP_ID),
        Map.entry(InventoryPackets.DELETE_REQUEST,InventoryPackets.DELETE_ID),
        Map.entry(InventoryPackets.WEAPON_UNLOAD_REQUEST,InventoryPackets.WEAPON_UNLOAD_ID),
        Map.entry(PortalPackets.INTERACT_CLASS,PortalPackets.INTERACT_ID),
        Map.entry(PortalPackets.STATUS_CLASS,PortalPackets.STATUS_ID),
        Map.entry(szserver.net.SuicideCommand.REQUEST,szserver.net.SuicideCommand.PACKET_ID),
        Map.entry("509412964",1772), // the client sets one of its own attributes
        Map.entry("423821855",1842),Map.entry("1491633278",1628),
        Map.entry("23110596",212),Map.entry("1932940545",1527),
        Map.entry("1859052360",1449),Map.entry("309659025",WEAPON_MODULE),Map.entry("953021737",366),
        Map.entry("446599111",598),Map.entry("1950979903",1138),
        Map.entry("1995052022",271),Map.entry("1573514500",286),Map.entry("772174330",576),Map.entry("1574252392",1479),Map.entry("688136407",2032),Map.entry("1502412354",830), // signals
        Map.entry("738572698",STREAM_FIRE),Map.entry("1732415882",280),
        Map.entry("1603754623",928),Map.entry("1619370828",240),
        Map.entry("1308160046",1022),Map.entry("365897350",1435),
        Map.entry("1689493828",1464),Map.entry("1960490407",718),
        Map.entry("548323788",1927),Map.entry("1996782385",490),Map.entry("1005083822",1384),Map.entry("1866311703",843),Map.entry("915692499",536),Map.entry("810367452",1297),Map.entry("932175231",352),Map.entry("1806289434",383),Map.entry("1838605816",1037),Map.entry("1135814285",1676),Map.entry("562522449",584),
        Map.entry("1166767938",693),Map.entry("1980213750",1741),Map.entry("1615909539",695),Map.entry("1048773550",466),
        Map.entry("1256345311",1989),Map.entry("427160332",785),Map.entry("483699689",szserver.net.DialogPackets.OPTION_ID),Map.entry("1936652290",szserver.net.DialogPackets.CLOSED_ID),Map.entry("802387123",szserver.net.DialogPackets.STEP_ID),Map.entry("1273125867",113),Map.entry("200820005",557),Map.entry("1389180139",1038),
        Map.entry("1879366252",2060),Map.entry("1945580517",562),Map.entry("1174074903",ScreenshotPackets.RESPONSE),
        Map.entry(szserver.net.QuestPackets.TRACK_CLASS,szserver.net.QuestPackets.TRACK_ID),Map.entry(szserver.net.QuestPackets.JOURNAL_CLASS,szserver.net.QuestPackets.JOURNAL_ID),Map.entry(szserver.net.QuestPackets.COMPLETE_CLASS,szserver.net.QuestPackets.COMPLETE_ID),Map.entry(szserver.net.QuestPackets.FAIL_CLASS,szserver.net.QuestPackets.FAIL_ID),
        Map.entry(szserver.net.ContractPackets.REQUEST_CLASS,szserver.net.ContractPackets.REQUEST),Map.entry(szserver.net.ContractPackets.ACCEPT_CLASS,szserver.net.ContractPackets.ACCEPT),
        Map.entry(szserver.net.ContractPackets.REJECT_CLASS,szserver.net.ContractPackets.REJECT),Map.entry(szserver.net.ContractPackets.DROP_CLASS,szserver.net.ContractPackets.DROP),
        Map.entry("1070057633",1125),Map.entry("268444551",1640),Map.entry("790563999",314),Map.entry("556328437",312),Map.entry("1237054203",947),Map.entry("947027714",2001),Map.entry("1463162056",1325),
        Map.entry("1191655616",453),Map.entry("1440139235",580),Map.entry("831546769",799),Map.entry("1230459661",1342),Map.entry("1935296053",1729),
        Map.entry("793462204",1866),Map.entry("1707420857",2046),Map.entry("1203313822",2076),Map.entry("1308317870",1549),
        Map.entry("320225018",307),Map.entry("958290315",2025),Map.entry("466075094",1301),Map.entry("1032182934",1235)); // New Year tree
    public static int registered(String name){return IDS.getOrDefault(name,0);}
    public static Map<String,Integer> entries(){return IDS;}
    private GameplayPacketAliases(){}
}
