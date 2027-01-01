package szserver.net;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Request and response type numbers: kit <-> Rust client. Bad input gives null and is counted in {@link #dropped}.
 *
 * Bodies are {i32 sequence; i16 type; type body}. "backend" selects the registry:
 *   false = PacketCFRequest / PacketFCResponse   (kit 466 / 921,  Rust 525 / 1784)
 *   true  = PacketCFBRequest / PacketBCResponse  (kit 785 / 1524, Rust 1512 / 123), the packet inside the proxy wrapper
 * {@link #backendBody} removes the wrapper of a request, {@link #backendReply} adds the one of a reply.
 */
final class RustRpc {
    private RustRpc(){}
    static final int RUST_CFB_REQUEST=1512,RUST_BC_RESPONSE=123;
    private static final int MAX_BODY=1<<20;
    /** Not converted, by reason and type name. */
    public static final Map<String,LongAdder> dropped=new ConcurrentHashMap<>();
    /** Converted or answered, by type name. */
    public static final Map<String,LongAdder> converted=new ConcurrentHashMap<>();

    private static final String REQ_CF = "29 0 RequestCFOpsChallengeInfo;99 1 RequestCFCasesCount;- 2 RequestCFRaventShopDebug;- 3 RequestCFRaventBuyoutItem;31 4 RequestCFCoresList;"
        + "22 5 RequestCFReichstagPlayerLifetimeStats;75 6 RequestCFIgnoreList;60 7 RequestCFSearchPersonalStorageItems;55 8 RequestCFRerollModule;"
        + "27 9 RequestCFArcadeClassSlotAvailability;18 10 RequestCFSchemeDialogNPCs;56 11 RequestCFGrantCaseOpen;25 12 RequestCFMappingsKey;"
        + "- 13 RequestCFSequenceEpisodeData;- 14 RequestCFRaventAccess;40 15 RequestCFCheckAccessBlockOnLeaveDMZ;54 16 RequestCFPrestigeRankedAccess;"
        + "44 17 RequestCFHideoutEntranceData;90 18 PacketFactionsGet;- 19 RequestCFConfigSave;106 20 RequestCFDMZIISampleConversionConfig;"
        + "101 21 RequestCFArcadeAccess;10 22 RequestCFRecordsList;92 23 RequestCFScopeZoomSwitch;38 24 RequestCFEpisodeChallenges;"
        + "34 25 RequestCFNewYearRewardMap;102 26 RequestCFLootboxStalcoinSellItems;14 27 RequestCFArenaStats;86 28 RequestCFTriumphsList;"
        + "- 29 RequestCFClaimLeagueReward;73 30 RequestCFLootboxMultiSellItems;97 31 RequestCFGuideStatus;68 32 RequestCFVendorPackData;"
        + "8 33 RequestCFDMZIICaseOpen;32 34 RequestCFReichstagUpgradeIndustry;66 35 RequestCFDMZIIPlayerLifetimeStats;"
        + "7 36 RequestCFEpisodeCategorisedGlobalMilestones;48 37 RequestCFGetItemsIndexes;6 38 RequestCFCanUsePostman;82 39 RequestCFUnlockedAchievements;"
        + "72 40 RequestCFOverloadArtefact;35 41 RequestCFEquipNewYearItems;76 42 RequestCFRumours;96 43 RequestCFInvestAllUninvestedToys;"
        + "63 44 RequestCFCompletedGuides;74 45 RequestCFEpisodeCategorisedChallenges;15 46 RequestCFDisassembledList;26 47 RequestCFCraftModule;"
        + "9 48 RequestCfFeatureFlagsEntries;57 49 RequestCFSeasonPassChallengesList;3 50 RequestCFLootboxMultiOpen;80 51 RequestCFArcadeLevel;"
        + "- 52 RequestCFUpgradeableMotifStaticData;91 53 RequestCFOpenSeasonPassLootbox;30 54 RequestCFRerollCompletionReward;20 55 RequestCFFrontlineStats;"
        + "- 56 RequestCFEventHubDebugState;79 57 RequestCFStreamBattleTasks;94 58 RequestCFSeasonPassActivitiesUpdateState;70 59 RequestCFSnowmanFeed;"
        + "- 60 RequestCFSendSantaLetter;2 61 RequestCFAlbumsInfo;53 62 RequestCFUpgradeItem;- 63 PacketCFClaimEpisodeSequenceReward;"
        + "49 64 RequestCFBureauFetchData;- 65 RequestCFOwnedPlayerRecords;43 66 RequestCFGetAvailableCustomisationElements;103 67 RequestCFGetRollState;"
        + "11 68 RequestCFOpsWeeklyRewardState;33 69 RequestCFModulesList;- 70 RequestCFUpgradeableMotifProgress;51 71 RequestCFDisassembleModules;"
        + "5 72 RequestCFAchievementsStorageSelf;61 73 RequestCFProfileDataSelf;62 74 RequestCFPatrolSystemDebug;104 75 RequestCFDMZIIUpgradeIndustry;"
        + "98 76 RequestCFReichstagConvertClassExperience;69 77 RequestCFSeasonPassTasksList;12 78 RequestCFRestoreItem;45 79 RequestCFClaimWeeklyReward;"
        + "24 80 RequestCFKnownFurniturePaints;81 81 RequestCFShopConfig;36 82 RequestCFShufflebagReceivedItems;89 83 RequestCFClaimDailyReward;"
        + "77 84 RequestCFRemoversList;- 85 RequestCFSetVisualUpgradeLevel;4 86 RequestCFOwnTreeStorage;87 87 RequestCFCalendarData;"
        + "88 88 RequestCFRestoreArtefact;84 89 RequestCFSampleConversionConfig;16 90 RequestCFFrontlineCaseOpen;- 91 RequestCFRudolfStats;"
        + "17 92 RequestCFNewYearOpenRewardMapTile;39 93 RequestCFOpsGetWeeklyReward;52 94 RequestCFGameObjectConfiguration;95 95 RequestCFDMZIISpawnVotes;"
        + "- 96 RequestCFStartScanning;105 97 RequestCFUnlockedHandbookItems;- 98 RequestCFConfigDelete;85 99 RequestCFLootboxMultiRerollItems;"
        + "59 100 RequestCFHasAccessOperations;46 101 RequestCFObjectTags;28 102 RequestCFSampleConversionRequest;23 103 RequestCFDMZIISampleConversionRequest;"
        + "0 104 RequestCFTreasuryBonusCount;42 105 RequestCFOpenObjectActivationSettings;37 106 PacketCFGetSavedInventories;"
        + "71 107 RequestCFBureauNeedShowLastReward;19 108 RequestCFStreamBattleStreamerChallenges;13 109 RequestCFNpcConfigUploadCheck;"
        + "41 110 RequestCFOpsPickWeeklyReward;64 111 RequestCFOpsRerollWeeklyRewards;67 112 RequestCfOpenBarter;58 113 RequestCFOpsMapCompletionReward;"
        + "100 114 RequestCFTestAvailabilityRules;- 115 RequestCFEventHubDebugSnapshot;21 116 RequestCFRestoreModules;"
        + "65 117 RequestCFHideoutAvailableWeatherPresets;1 118 RequestCFLocationsList;- 119 RequestCFClaimEpisodeChallenge;50 120 RequestCFPatrolInstanceDebug;"
        + "47 121 RequestCFReceiveCompoundWeaponModule;78 122 RequestCFGetRaventBonusPoints;83 123 RequestCFReichstagCaseOpen;93 124 RequestCFEncagedCaseOpen;";
    private static final String RSP_CF = "93 0 RequestCFHideoutEntranceData$Response;- 1 RequestCFOwnedPlayerRecords$Response;59 2 ObjectiveClientStatus$WorldEventStatus;"
        + "48 3 RequestCFModulesList$Response;0 4 RequestCFUpgradeItem$Response;14 5 RequestCFGetRollState$Response;- 6 RequestCFClaimEpisodeChallenge$Response;"
        + "22 7 RequestCFMappingsKey$Response;- 8 RequestCFRudolfStats$Response;- 9 RequestCFClaimLeagueReward$Response;"
        + "- 10 RequestCFSetVisualUpgradeLevel$Response;63 11 RequestCFRecordsList$AlbumsResponse;- 12 RequestCFConfigSave$Response;"
        + "104 13 RequestCFOpsPickWeeklyReward$Response;10 14 RequestCFPatrolSystemDebug$Response;102 15 RequestCFNewYearOpenRewardMapTile$Response;"
        + "76 16 RequestCFProfileDataSelf$Response;20 17 RequestCFGetAvailableCustomisationElements$Response;55 18 RequestCFTestAvailabilityRules$Response;"
        + "60 19 RequestCFArcadeAccess$Response;71 20 RequestCFLootboxMultiRerollItems$Response;21 21 RequestCFUnlockedAchievements$Response;"
        + "82 22 RequestCFCompletedGuides$Response;32 23 RequestCFShufflebagReceivedItems$Response;15 24 RequestCFReichstagPlayerLifetimeStats$Response;"
        + "95 25 RequestCFSeasonPassChallengesList$Response;42 26 RequestCFSeasonPassActivitiesUpdateState$Response;43 27 RequestCFLocationsList$Response;"
        + "87 28 RequestCFTriumphsList$Response;17 29 RequestCFUnlockedHandbookItems$Response;88 30 RequestCFPatrolInstanceDebug$Response;"
        + "30 31 RequestCFBureauFetchData$Response;- 32 RequestCFStartScanning$Response;103 33 RequestCFEpisodeCategorisedGlobalMilestones$Response;"
        + "99 34 RequestCFRecordsList$QueueResponse;81 35 RequestCFSeasonPassTasksList$Response;98 36 RequestCFRestoreItem$Response;"
        + "- 37 RequestCFRaventBuyoutItem$Response;26 38 RequestCFIgnoreList$Ignorelist;7 39 RequestCFSearchPersonalStorageItems$Response;"
        + "- 40 PacketCFClaimEpisodeSequenceReward$Response;8 41 RequestCfFeatureFlagsEntries$Response;40 42 RequestCFArcadeClassSlotAvailability$Response;"
        + "74 43 RequestCFLootboxMultiSellItems$Response;73 44 RequestCFCheckAccessBlockOnLeaveDMZ$Response;49 45 RequestCFRemoversList$Response;"
        + "33 46 RequestCFEpisodeCategorisedChallenges$Response;100 47 RequestCFOpsChallengeInfo$Response;45 48 RequestCFArcadeLevel$Response;"
        + "94 49 RequestCFKnownFurniturePaints$Response;- 50 RequestCFEventHubDebugState$Response;24 51 RequestCFReichstagConvertClassExperience$Response;"
        + "38 52 RequestCFSchemeDialogNPCs$Response;39 53 RequestCFDMZIISampleConversionConfig$Response;85 54 RequestCFVendorPackData$Response;"
        + "- 55 RequestCFEventHubDebugSnapshot$Response;56 56 RequestCFOpsGetWeeklyReward$Response;- 57 RequestCFRaventShopDebug$Response;"
        + "50 58 RequestCFShopConfig$Response;11 59 RequestCFEquipNewYearItems$Response;12 60 PacketCFGetSavedInventories$Response;"
        + "28 61 RequestCFScopeZoomSwitch$Response;16 62 RequestCFOpsWeeklyRewardState$Response;90 63 RequestCFSampleConversionRequest$Response;"
        + "62 64 RequestCFBureauNeedShowLastReward$Response;- 65 RequestCFRaventAccess$Response;54 66 RequestCFOpenObjectActivationSettings$Response;"
        + "72 67 RequestCFTreasuryBonusCount$Response;65 68 RequestCFDMZIISampleConversionRequest$Response;1 69 RequestCFStreamBattleStreamerChallenges$Response;"
        + "13 70 RequestCFCraftModule$Response;64 71 RequestCFAchievementsStorageSelf$Response;83 72 RequestCFArenaStats$Response;"
        + "6 73 RequestCFOpsMapCompletionReward$Response;35 74 RequestCFCanUsePostman$Response;77 75 RequestCFFrontlineStats$Response;"
        + "80 76 RequestCFSnowmanFeed$Response;97 77 RequestCFRestoreModules$Response;3 78 PacketFactionsGet$Response;"
        + "75 79 RequestCFGetRaventBonusPoints$Response;18 80 RequestCFSampleConversionConfig$Response;61 81 RequestCFDisassembleModules$Response;"
        + "23 82 RequestCFObjectTags$Response;29 83 RequestCFHideoutAvailableWeatherPresets$Response;51 84 RequestCFOwnTreeStorage$Response;"
        + "57 85 RequestCFAlbumsInfo$Response;86 86 RequestCFGetItemsIndexes$Response;- 87 RequestCFUpgradeableMotifProgress$Response;"
        + "- 88 RequestCFSequenceEpisodeData$Response;68 89 RequestCfOpenBarter$Response;96 90 RequestCFRecordsList$Response;"
        + "92 91 RequestCFEpisodeChallenges$Response;36 92 RequestCFOverloadArtefact$Response;79 93 RequestCFDisassembledList$Response;"
        + "47 94 RequestCFClaimDailyReward$Response;25 95 RequestCFNpcConfigUploadCheck$Response;2 96 RequestCFGameObjectConfiguration$Response;"
        + "89 97 RequestCFRestoreArtefact$Response;5 98 RequestCFLootboxStalcoinSellItems$Response;66 99 RequestCFCasesCount$Response;"
        + "58 100 RequestCFInvestAllUninvestedToys$Response;70 101 RequestCFReceiveCompoundWeaponModule$Response;37 102 RequestCFStreamBattleTasks$Response;"
        + "- 103 RequestCFSendSantaLetter$Response;41 104 RequestCFDMZIIUpgradeIndustry$Response;69 105 RequestCFDMZIIPlayerLifetimeStats$Response;"
        + "53 106 RequestCFRerollCompletionReward$Response;91 107 RequestCFDMZIISpawnVotes$Response;44 108 RequestCFLootboxMultiOpen$Response;"
        + "27 109 RequestCFCoresList$Response;84 110 RequestCFHasAccessOperations$Response;67 111 RequestCFNewYearRewardMap$Response;"
        + "9 112 RequestCFRumours$Response;- 113 RequestCFConfigDelete$Response;19 114 RequestCFOpsRerollWeeklyRewards$Response;"
        + "- 115 RequestCFUpgradeableMotifStaticData$Response;4 116 RequestCFCalendarData$Response;52 117 ObjectiveClientStatus$TextStatus;"
        + "101 118 RequestCFReichstagUpgradeIndustry$Response;78 119 RequestCFGuideStatus$Response;46 120 RequestCFClaimWeeklyReward$Response;"
        + "34 121 RequestCFOpenSeasonPassLootbox$Response;31 122 RequestCFPrestigeRankedAccess$Response;";
    private static final String REQ_CB = "74 0 RequestCBTournamentDebugTournamentMainData;43 1 RequestCBPrestigePlayerRatings;10 2 RequestCBPlayerNewYearRating;"
        + "19 3 RequestCBRatingCurrencyBalanceDMZ;104 4 RequestCBSBattle26GetVoteState;102 5 RequestCBPlayerPossibleAccessBlockDurationDMZ;"
        + "22 6 RequestCBClansCommonInfo;3 7 RequestCBTakeDLC;37 8 RequestCBForeignTreeStorage;72 9 RequestCBInsideLastSessionStats;"
        + "90 10 RequestCBStreamBattleCodes;50 11 RequestCBPrestigeRatingLeaderboard;99 12 RequestCBEpisodeCategorisedGlobalProgress;"
        + "94 13 RequestCBGetOpsMatchmakingStatus;17 14 RequestCBIsBannedForHacks;5 15 RequestCBInsidePreQueueBetBuffReRoll;"
        + "36 16 RequestCBPrestigeBetCoinsBalance;105 17 RequestCBClanPlayerClanMembershipRecords;112 18 RequestCBFrontlineActiveTasks;"
        + "42 19 RequestCBActiveBonusCode;32 20 RequestCBClanTournamentMeetings;59 21 RequestCBUnreadMailCount;67 22 RequestCBTournamentDebugClanList;"
        + "64 23 RequestCBIssueGameToken;- 24 RequestCBRaventMatchmakingData;114 25 RequestCBGetBruteforceResetTime;52 26 RequestCBCancelResetSecurityCode;"
        + "113 27 RequestCBArcadeMapList;28 28 RequestCBUpdateSecurityMode;73 29 RequestCBTournamentDebugListTournaments;2 30 PacketFriendInvitationInfo;"
        + "18 31 RequestCBClanMembersOnline;80 32 PacketCheckWelcomeCodeAvailability;66 33 RequestCBDebugClanMembersList;75 34 RequestCBPrestigeRatingState;"
        + "63 35 RequestCBGetSecurityState;- 36 RequestCBRaventRatingState;- 37 RequestCBRaventBetCoinsBalance;39 38 RequestCBClanParticipatedTournamentsIds;"
        + "11 39 RequestCBGameHistoryDmz;47 40 RequestCBClanWithdrawTournamentApplication;78 41 RequestCBArcadeSessionList;93 42 RequestCBClanActiveJoinRequest;"
        + "30 43 RequestCBClanTournamentRestriction;12 44 RequestCBClanPreviousTournamentGrid;23 45 RequestCBDMZIIPreQueuePartyState;"
        + "46 46 RequestCBDebugClanFullInfo;- 47 RequestCBRudolfAttempts;87 48 RequestCBClanCancelRequest;65 49 RequestCBCustomisationPlayerCard;"
        + "53 50 RequestCBActiveTournamentInfo;- 51 RequestCBRaventMatchHistory;20 52 RequestCBFriends;108 53 RequestCBClanSeasonData;"
        + "98 54 RequestCBHasActiveTwitchCampaign;29 55 RequestCBDebugValidateClanTagName;- 56 RequestCBSearchNewYearGrantsLeaderboard;"
        + "- 57 RequestCBRaventLeaveBanDuration;16 58 RequestCBClanTournamentsHistory;110 59 RequestCBInsidePlayerSessionsHistory;"
        + "40 60 RequestCBCheckDLCOwnership;24 61 RequestCBVoiceChannelJoin;9 62 RequestCBOperationsRatingLeaderboard;85 63 RequestCBExtendedTournamentInfo;"
        + "13 64 RequestCBClanOffSeasonLeaderboard;6 65 RequestCBPrestigeLobbyState;61 66 RequestCBMailMessages;25 67 RequestCBClanWalletBalance;"
        + "34 68 RequestCBClanSeasonLeaderboard;49 69 RequestCBResetSecurityCode;57 70 RequestCBLeagueDmzThresholds;14 71 RequestCBUserShortSearch;"
        + "76 72 RequestCBClanFullInfo;95 73 RequestCFNewYearLeaderboardParticipantsCount;44 74 RequestCBClanMemberFullInfo;"
        + "111 75 RequestCBAppliedTournamentInfo;68 76 RequestCBNewYearGetGlobalGrantsProgress;31 77 RequestCBPremiumSale;15 78 RequestCBFrontlineJoin;"
        + "79 79 RequestCBPrestigeLobbyJoinByCode;45 80 RequestCBClanTournamentCanJoinFightCheck;89 81 RequestCBPersonalDmzRating;"
        + "115 82 RequestCBDeleteMailMessages;106 83 RequestCBTournamentDebugLogs;1 84 RequestCBMatchMakerStatus;71 85 RequestCBPrestigeMatchHistory;"
        + "41 86 RequestCBDmzRatingAccessCheck;38 87 RequestCBStreamBattleResults;91 88 RequestCBDebugClansList;33 89 RequestCBClanMembers;"
        + "92 90 RequestCBRequestMatchmakingData;109 91 RequestCBDebugClanSeasonData;54 92 RequestCBClanLastSeasonStats;101 93 RequestCBPlayerDmzRating;"
        + "82 94 RequestCBInsideBetCoinsBalance;69 95 RequestCBNewYearGrantsLeaderboard;55 96 RequestCBOpenArenaList;7 97 RequestCBClanList;"
        + "96 98 RequestCBClanTournamentStatus;0 99 RequestCBClanTournamentHistoryGridRecord;86 100 RequestCBInsidePreQueueBetBuff;70 101 RequestCBTopDmzPlayers;"
        + "56 102 RequestCBSetSecurityCode;51 103 RequestCBFriendNewYearTrees;77 104 RequestCBClanTournamentClanFightsHistoryForDate;"
        + "35 105 RequestCBClanSeasonAllianceTop;8 106 RequestCBOperationsRatingPlayerState;26 107 RequestCBClanTournamentClanFightsHistoryBatch;"
        + "84 108 RequestCBClanTournamentHistoryGridRecordsInfo;27 109 RequestCBLastGameStatsDmz;100 110 RequestCBPlayerRatingPosition;"
        + "4 111 RequestCBInsideTopPlayers;- 112 RequestCBEventHubDebugState;21 113 RequestCBEncagedPreQueueStart;"
        + "58 114 RequestCBOperationsRatingFriendsLeaderboard;103 115 RequestCBTriumphFactionRaceData;97 116 RequestCBInsideAvailableLocations;"
        + "60 117 RequestCBNewYearLeaderboard;- 118 RequestCBRaventRatingLeaderboard;81 119 RequestCBTournamentDebugGridData;"
        + "88 120 RequestCBInsidePlayerRatingData;107 121 RequestCBSBattle26Vote;62 122 RequestCBPrestigeLobbyCreate;48 - VoiceSetup;83 - VoiceLogin;";
    private static final String RSP_CB = "0 0 RequestCBExtendedTournamentInfo$Response;34 1 RequestCBRatingCurrencyBalanceDMZ$Response;"
        + "78 2 RequestCBClanTournamentClanFightsHistoryForDate$Response;85 3 RequestCBNewYearLeaderboard$Response;"
        + "70 4 RequestCBTournamentDebugGridData$Response;31 5 RequestCBClanParticipatedTournamentsIds$Response;98 6 SecResponseResultInstant;"
        + "27 7 RequestCBDebugClansList$Response;71 8 RequestCBGetOpsMatchmakingStatus$Response;114 9 RequestCBActiveTournamentInfo$Response;"
        + "119 10 RequestCBPrestigeRatingState$Response;64 11 RequestCBInsidePlayerSessionsHistory$Response;17 12 RequestCBArcadeMapList$ArcadeMapList;"
        + "68 13 RequestCBPlayerPossibleAccessBlockDurationDMZ$Response;26 14 RequestCBPlayerDmzRating$Response;"
        + "55 15 RequestCBClanPlayerClanMembershipRecords$Response;91 16 RequestCBTournamentDebugLogs$Response;"
        + "53 17 RequestCBClanTournamentHistoryGridRecord$Response;44 18 RequestCBClanFullInfo$Response;115 19 WEStatusState$WEStatusStateEmpty;"
        + "13 20 RequestCBClanSeasonAllianceTop$Response;99 21 RequestCBDebugClanMembersList$Response;5 22 RequestCBPersonalDmzRating$Response;"
        + "102 23 WEStatusState$WEStatusStateSimple;15 24 SecResponseState;107 25 RequestCBCheckDLCOwnership$Response;"
        + "57 26 RequestCBTournamentDebugClanList$Response;118 27 RequestCBClanMembersOnline$Response;116 28 RequestCBIsBannedForHacks$Response;"
        + "52 29 RequestCBClanCancelRequest$Response;106 30 RequestCBTopDmzPlayers$Response;84 31 OccurrenceStateSnowstorm;"
        + "35 32 RequestCBPrestigeLobbyState$Response;90 33 RequestCBClanTournamentRestriction$Response;37 34 OccurrenceStateEjection;"
        + "83 35 RequestCFNewYearLeaderboardParticipantsCount$Response;65 36 RequestCBCustomisationPlayerCard$Response;"
        + "29 37 RequestCBPrestigeBetCoinsBalance$Response;117 38 PacketCheckWelcomeCodeAvailability$Response;54 39 RequestCBPrestigeMatchHistory$Response;"
        + "58 40 RequestCBInsidePreQueueBetBuffReRoll$Response;41 41 SecResponseResult;59 42 RequestCBFriendNewYearTrees$Response;"
        + "103 43 RequestCBPrestigeRatingLeaderboard$Response;21 44 RequestCBFriends$FriendList;87 45 RequestCBPlayerNewYearRating$Response;"
        + "67 46 RequestCBDebugClanFullInfo$Response;77 47 RequestCBOperationsRatingLeaderboard$Response;28 48 RequestCBClanTournamentMeetings$Response;"
        + "79 49 WEAirdropTeamBasedStatusState;43 50 RequestCBClanTournamentHistoryGridRecordsInfo$Response;36 51 RequestCBFrontlineJoin$Response;"
        + "- 52 RequestCBRaventLeaveBanDuration$Response;81 53 RequestCBRequestMatchmakingData$Response;10 54 PacketFriendInvitationInfo$Response;"
        + "12 55 RequestCBInsideLastSessionStats$Response;39 56 RequestCBDmzRatingAccessCheck$Response;23 57 RequestCBClanTournamentCanJoinFightCheck$Response;"
        + "96 58 RequestCBEncagedPreQueueStart$Response;8 59 RequestCBGameHistoryDmz$Response;49 60 RequestCBSBattle26GetVoteState$Response;"
        + "42 61 RequestCBClanPreviousTournamentGrid$Response;62 62 RequestCBSBattle26Vote$Response;73 63 RequestCBLeagueDmzThresholds$Response;"
        + "88 64 RequestCBInsidePlayerRatingData$Response;111 65 RequestCBInsideBetCoinsBalance$Response;48 66 RequestCBUserShortSearch$Response;"
        + "72 67 RequestCBNewYearGrantsLeaderboard$Response;104 68 RequestCBPremiumSale$PremiumCostResponse;11 69 RequestCBClansCommonInfo$Response;"
        + "16 70 RequestCBClanSeasonData$Response;25 71 RequestCBDebugValidateClanTagName$Response;110 72 SecResponseResultToken;"
        + "66 73 RequestCBPlayerRatingPosition$Response;40 74 RequestCBStreamBattleResults$Response;75 75 RequestCBClanWithdrawTournamentApplication$Response;"
        + "30 76 RequestCBDeleteMailMessages$Response;22 77 RequestCBInsideAvailableLocations$Response;95 78 WEAirdropStatusState;"
        + "1 79 RequestCBActiveBonusCode$Response;105 80 RequestCBUnreadMailCount$Response;- 81 RequestCBRaventMatchmakingData$Response;"
        + "89 82 RequestCBOperationsRatingFriendsLeaderboard$Response;56 83 RequestCBMatchMakerStatus$Response;45 84 WEStatusState$WEStatusStateComposite;"
        + "76 85 RequestCBInsidePreQueueBetBuff$Response;101 86 RequestCBClanSeasonLeaderboard$Response;- 87 RequestCBRudolfAttempts$Response;"
        + "94 88 RequestCBDebugClanSeasonData$Response;7 89 RequestCBNewYearGetGlobalGrantsProgress$Response;19 90 RequestCBOpenArenaList$Response;"
        + "51 91 RequestCBTournamentDebugTournamentMainData$Response;- 92 RequestCBEventHubDebugState$Response;3 93 RequestCBClanTournamentStatus$Response;"
        + "92 94 RequestCBClanList$Response;74 95 RequestCBPrestigePlayerRatings$Response;69 96 RequestCBStreamBattleCodes$Response;"
        + "86 97 RequestCBDMZIIPreQueuePartyState$Response;109 98 RequestCBLastGameStatsDmz$Response;- 99 RequestCBRaventMatchHistory$Response;"
        + "- 100 OccurrenceStateWorldTimeline;63 101 RequestCBTournamentDebugListTournaments$Response;80 102 RequestCBClanMembers$Response;"
        + "33 103 RequestCBClanTournamentClanFightsHistoryBatch$Response;100 104 RequestCBClanWalletBalance$Response;120 105 RequestCBInsideTopPlayers$Response;"
        + "47 106 RequestCBMailMessages$MailMessages;50 107 RequestCBPrestigeLobbyCreate$Response;82 108 RequestCBOperationsRatingPlayerState$Response;"
        + "- 109 RequestCBSearchNewYearGrantsLeaderboard$Response;- 110 RequestCBRaventRatingLeaderboard$Response;"
        + "112 111 RequestCBClanActiveJoinRequest$Response;4 112 RequestCBFrontlineActiveTasks$Response;6 113 RequestCBTakeDLC$Response;"
        + "- 114 OccurrenceStateElectricStorm;9 115 RequestCBClanMemberFullInfo$Response;18 116 RequestCBEpisodeCategorisedGlobalProgress$Response;"
        + "14 117 RequestCBForeignTreeStorage$Response;20 118 RequestCBArcadeSessionList$ArcadeSessionList;24 119 RequestCBClanOffSeasonLeaderboard$Response;"
        + "93 120 WEStatusState;2 121 RequestCBPrestigeLobbyJoinByCode$Response;- 122 RequestCBRaventBetCoinsBalance$Response;"
        + "38 123 RequestCBClanTournamentsHistory$Response;- 124 RequestCBRaventRatingState$Response;46 125 RequestCBAppliedTournamentInfo$Response;"
        + "61 126 RequestCBTriumphFactionRaceData$Response;60 127 RequestCBVoiceChannelJoin$Response;113 128 RequestCBHasActiveTwitchCampaign$Response;"
        + "97 129 RequestCBClanLastSeasonStats$Response;108 - VoiceSetup$Response;32 - VoiceLogin$Response;";

    private static final class Table {
        final Map<Integer,String> byKit=new HashMap<>(),byRust=new HashMap<>();
        final Map<String,Integer> kit=new HashMap<>(),rust=new HashMap<>();
        Table(String rows){
            for(String row:rows.split(";")){
                String[] p=row.split(" ");
                if(!p[0].equals("-")){int k=Integer.parseInt(p[0]);byKit.put(k,p[2]);kit.put(p[2],k);}
                if(!p[1].equals("-")){int r=Integer.parseInt(p[1]);byRust.put(r,p[2]);rust.put(p[2],r);}
            }
        }
    }
    private static final Table[] REQUESTS={new Table(REQ_CF),new Table(REQ_CB)},RESPONSES={new Table(RSP_CF),new Table(RSP_CB)};

    /** Bodies differ between the clients, never passed on. */
    private static final Set<String> CHANGED_REQUESTS=Set.of("RequestCBVoiceChannelJoin");
    private static final Set<String> CHANGED_RESPONSES=Set.of("RequestCBVoiceChannelJoin$Response",
        "RequestCfFeatureFlagsEntries$Response");

    /**
     * Rust request -> {response type, hex body} for requests without a handler; the smallest body the client accepts.
     * Requests that have a handler must not be listed, or they would be answered twice.
     */
    private static final Map<String,String[]> EMPTY=new HashMap<>();
    private static void empty(String response,String hex,String... names){
        for(String name:names){int at=name.indexOf(' ');String request=at<0?name:name.substring(0,at),answer=at<0?name+response:name.substring(at+1);
            EMPTY.put(request,new String[]{answer,hex});}
    }
    static {
        String r="$Response",none="00000000",absent="01";
        // {i32 count = 0}
        empty(r,none,"RequestCFIgnoreList RequestCFIgnoreList$Ignorelist","RequestCFUnlockedHandbookItems","RequestCFOwnedPlayerRecords","RequestCFCompletedGuides",
            "RequestCFKnownFurniturePaints","RequestCFHideoutAvailableWeatherPresets","RequestCFEpisodeChallenges","RequestCFEpisodeCategorisedChallenges",
            "RequestCFEpisodeCategorisedGlobalMilestones","RequestCFSeasonPassChallengesList","RequestCFStreamBattleStreamerChallenges","RequestCFOpsChallengeInfo",
            "RequestCFShufflebagReceivedItems",
            "RequestCBArcadeMapList RequestCBArcadeMapList$ArcadeMapList",
            "RequestCBArcadeSessionList RequestCBArcadeSessionList$ArcadeSessionList","RequestCBClansCommonInfo","RequestCBClanList","RequestCBClanMembers",
            "RequestCBClanTournamentsHistory","RequestCBPremiumSale RequestCBPremiumSale$PremiumCostResponse");
        // {i32 value = 0}
        empty(r,none,"RequestCFArcadeLevel","RequestCBInsideBetCoinsBalance");
        // {bool = false}
        empty(r,"00","RequestCBHasActiveTwitchCampaign","PacketCheckWelcomeCodeAvailability");
        // {bool access = false; nullable text = absent}
        empty(r,"0001","RequestCFArcadeAccess","RequestCFRaventAccess","RequestCFBureauNeedShowLastReward");
        // {nullable record = absent}
        empty(r,absent,"RequestCBClanFullInfo","RequestCBClanMemberFullInfo","RequestCBClanTournamentStatus");
        empty(r,absent+none,"RequestCBClanSeasonData","RequestCBClanActiveJoinRequest");
        // nullable operation; FinalRewardCount {UTF runId, i32, i32}; BureauProgress {i8 progress, i32 reward type, i32 number, map stageInvest}
        empty(r,"01"+"0000"+none+none+"00"+none+none+none,"RequestCFBureauFetchData");
        empty(r,"00"+none,"RequestCFHasAccessOperations");
        // {list, i32, bool}; {list, bool}; {i32, bool}; {i32, list}; i64; three i32
        empty(r,none+"00","RequestCBOpenArenaList","RequestCBPrestigeBetCoinsBalance","RequestCBRaventBetCoinsBalance");
        empty(r,none+none,"RequestCBStreamBattleCodes");
        empty(r,none+none,"RequestCBClanWalletBalance");
        empty(r,none+none+none,"RequestCBClanMembersOnline");
        // {nullable instant = absent; i32 or bool}
        empty(r,absent+none,"RequestCBGetBruteforceResetTime SecResponseResultInstant");
        empty(r,absent+"00","RequestCBIsBannedForHacks");
    }

    private static void count(Map<String,LongAdder> map,String key){if(map.size()<512||map.containsKey(key))map.computeIfAbsent(key,k->new LongAdder()).increment();}
    private static byte[] drop(String key){count(dropped,key);return null;}
    private static boolean malformed(byte[] body){return body==null||body.length<6||body.length>MAX_BODY;}
    private static int type(byte[] body){return (body[4]&255)<<8|body[5]&255;}
    private static byte[] retype(byte[] body,int length,int type){byte[] out=Arrays.copyOf(body,length);out[4]=(byte)(type>>>8);out[5]=(byte)type;return out;}

    /**
     * Rust request -> kit request, null = no counterpart, changed or malformed body. Game server requests change only the type.
     * Backend requests have a suffix {bool present; UTF}, which is removed. Its start is known only for the types the server
     * answers, so other types are not converted.
     */
    private static final Set<String> MAIL_REQUESTS=Set.of("RequestCBUnreadMailCount","RequestCBMailMessages","RequestCBDeleteMailMessages",
        "RequestCBFriends","RequestCBUserShortSearch","RequestCBForeignTreeStorage","RequestCBFriendNewYearTrees","RequestCBNewYearGetGlobalGrantsProgress",
        "RequestCBNewYearGrantsLeaderboard","RequestCBNewYearLeaderboard","RequestCBPlayerNewYearRating","RequestCBPlayerRatingPosition","RequestCFNewYearLeaderboardParticipantsCount");
    static byte[] request(boolean backend,byte[] rustBody){
        try{
            if(malformed(rustBody))return drop("request:malformed");
            Table table=REQUESTS[backend?1:0];int rust=type(rustBody);String name=table.byRust.get(rust);
            if(name==null)return drop("request:unknown type "+rust);
            Integer kit=table.kit.get(name);
            if(kit==null)return drop("request:Rust only "+name);
            if(CHANGED_REQUESTS.contains(name))return drop("request:changed body "+name);
            int end=rustBody.length;
            if(backend){
                if(name.equals("RequestCBGetSecurityState"))end=6;
                else if(name.equals("RequestCBIssueGameToken"))end=utf(rustBody,6);
                else if(MAIL_REQUESTS.contains(name)){count(converted,"request:"+name);return retype(rustBody,end,kit);} // the handler ignores the suffix
                else return drop("request:no handler "+name);
                if(!suffix(rustBody,end))return drop("request:malformed "+name);
            }
            count(converted,"request:"+name);return retype(rustBody,end,kit);
        }catch(RuntimeException broken){return drop("request:malformed");}
    }
    /** Offset after a UTF at the given offset. */
    private static int utf(byte[] body,int at){int end=at+2+((body[at]&255)<<8|body[at+1]&255);if(end>body.length)throw new IllegalArgumentException("utf");return end;}
    private static boolean suffix(byte[] body,int at){if(at>=body.length)return false;return body[at]==0?at+1==body.length:utf(body,at+1)==body.length;}

    /** Kit response -> Rust response, type number only. null = no counterpart or changed body. */
    static byte[] response(boolean backend,byte[] kitBody){return response(backend,kitBody,false);}
    /** later = build 96c7a884. */
    static byte[] response(boolean backend,byte[] kitBody,boolean later){
        try{
            if(malformed(kitBody))return drop("response:malformed");
            int kit=type(kitBody);String name=RESPONSES[backend?1:0].byKit.get(kit);
            if(name==null)return drop("response:unknown type "+kit);
            Integer rust=RESPONSES[backend?1:0].rust.get(name);
            if(rust==null)return drop("response:kit only "+name);
            if(name.equals("RequestCBMailMessages$MailMessages")||name.equals("RequestCFSearchPersonalStorageItems$Response")){ // one more field per row
                byte[] rows=Arrays.copyOfRange(kitBody,6,kitBody.length);rows=name.startsWith("RequestCB")?MailPackets.rustMessages(rows):MailPackets.rustSearchReply(rows);
                count(converted,"response:"+name);return MailPackets.reply(ByteBuffer.wrap(kitBody).getInt(),rust,rows);
            }
            if(name.equals("RequestCFProfileDataSelf$Response")){
                byte[] record=Arrays.copyOfRange(kitBody,6,kitBody.length);record=later?RustOutgoing.laterUserProfile(record):RustOutgoing.userProfile(record);
                if(record==null)return drop("response:profile record");
                count(converted,"response:"+name);return MailPackets.reply(ByteBuffer.wrap(kitBody).getInt(),rust,record);
            }
            if(CHANGED_RESPONSES.contains(name))return drop("response:changed body "+name);
            count(converted,"response:"+name);return retype(kitBody,kitBody.length,rust);
        }catch(RuntimeException|java.io.IOException broken){return drop("response:malformed");}
    }

    /** Empty Rust response for a request without a handler, or null (then use {@link #request}). */
    static byte[] emptyReply(boolean backend,byte[] rustRequestBody){
        try{
            if(malformed(rustRequestBody))return drop("reply:malformed");
            String name=REQUESTS[backend?1:0].byRust.get(type(rustRequestBody));if(name==null)return null;
            String[] answer=EMPTY.get(name);if(answer==null)return null;
            Integer rust=RESPONSES[backend?1:0].rust.get(answer[0]);if(rust==null)return drop("reply:no type "+answer[0]);
            byte[] body=HexFormat.of().parseHex(answer[1]),out=new byte[6+body.length];
            System.arraycopy(rustRequestBody,0,out,0,4);out[4]=(byte)(rust>>>8);out[5]=(byte)(int)rust;System.arraycopy(body,0,out,6,body.length);
            count(converted,"empty:"+name);return out;
        }catch(RuntimeException broken){return drop("reply:malformed");}
    }

    /** The same for the Java client: without an answer it asks again every time the page opens. */
    static byte[] kitEmptyReply(boolean backend,byte[] body){
        if(malformed(body))return null;
        String name=REQUESTS[backend?1:0].byKit.get(type(body));String[] answer=name==null?null:EMPTY.get(name);
        Integer kit=answer==null?null:RESPONSES[backend?1:0].kit.get(answer[0]);if(kit==null)return null;
        count(converted,"empty kit:"+name);return MailPackets.reply(ByteBuffer.wrap(body).getInt(),kit,HexFormat.of().parseHex(answer[1]));
    }
    /** Body of PacketClient2BackendProxyWrapper {varint id; body; bool} -> PacketCFBRequest body, null when it wraps another packet. */
    static byte[] backendBody(byte[] wrapper){
        try{
            if(wrapper==null||wrapper.length>MAX_BODY)return drop("wrapper:malformed");
            int id=0,at=0,shift=0,b;do{b=wrapper[at++];id|=(b&127)<<shift;shift+=7;}while(b<0&&shift<35);
            if(id!=RUST_CFB_REQUEST){count(dropped,"wrapper:packet "+id);return null;}
            if(wrapper.length-at<7)return drop("wrapper:malformed");
            return Arrays.copyOfRange(wrapper,at,wrapper.length-1);
        }catch(RuntimeException broken){return drop("wrapper:malformed");}
    }
    /** PacketBCResponse body -> PacketBackend2ClientProxyWrapper (Rust 2032). The client also accepts the bare packet. */
    static byte[] backendReply(byte[] rustResponseBody){
        if(rustResponseBody==null)return null;
        byte[] out=new byte[rustResponseBody.length+2];out[0]=RUST_BC_RESPONSE;System.arraycopy(rustResponseBody,0,out,1,rustResponseBody.length);return out;
    }

    /** Occurrence states, equal in both builds: 1 4 = bytes, t = instant (12), ? = nullable (byte 1 = absent) before the next item. */
    private static final Map<String,String> STATES=Map.of("OccurrenceStateEjection","?4t?t4?u11?t14","OccurrenceStateSnowstorm","?4t?t?u?t");
    /**
     * PacketFCOccurrenceData (kit 1495, Rust 389) {i32 n; n * {i32 kind; state; bool previous absent; state if present}},
     * state = {i16 type; fields}. Only the type numbers differ (ejection 37 -> 34, snowstorm 84 -> 31).
     */
    static byte[] occurrenceData(byte[] kitBody){
        try{
            if(kitBody==null||kitBody.length<4||kitBody.length>MAX_BODY)return drop("occurrence:malformed");
            byte[] out=kitBody.clone();ByteBuffer in=ByteBuffer.wrap(out);int n=in.getInt();
            if(n<0||n>1024)return drop("occurrence:count");
            for(int i=0;i<n;i++){
                int kind=in.getInt();if(kind<0||kind>3)return drop("occurrence:kind "+kind);
                if(!state(in))return null;
                if(in.get()==0&&!state(in))return null;
            }
            if(in.hasRemaining())return drop("occurrence:trailing");
            count(converted,"PacketFCOccurrenceData");return out;
        }catch(RuntimeException broken){return drop("occurrence:malformed");}
    }
    private static void skip(ByteBuffer in,String layout){
        for(int i=0;i<layout.length();i++){
            char c=layout.charAt(i);
            if(c=='?'){if(in.get()!=0)i++;continue;}
            int size=switch(c){case '1'->1;case '4'->4;case 't'->12;case 'u'->16;default->throw new IllegalStateException();};
            in.position(in.position()+size);
        }
    }
    /** Layouts by type number of the first build; "*" only occurs as the last state of a body. */
    private static final Map<Integer,String> RUST_STATES=Map.of(34,"?4t?t4?u11?t14",31,"?4t?t?u?t",114,"*",100,"*");
    /** Occurrence body with every type number replaced; null when it cannot be read. */
    static byte[] occurrenceTypes(byte[] body,java.util.function.IntUnaryOperator number){
        try{
            byte[] out=body.clone();ByteBuffer in=ByteBuffer.wrap(out);int n=in.getInt();if(n<0||n>1024)return null;
            for(int i=0;i<n;i++){in.getInt();do{
                int at=in.position(),type=in.getShort()&65535;String layout=RUST_STATES.get(type);if(layout==null)return null;in.putShort(at,(short)number.applyAsInt(type));
                if(layout.equals("*")){if(i<n-1)return null;return out;}skip(in,layout);
            }while(in.get()==0&&in.hasRemaining());}
            return in.hasRemaining()?null:out;
        }catch(RuntimeException broken){return null;}
    }
    private static boolean state(ByteBuffer in){
        int at=in.position(),kit=in.getShort()&65535;String name=RESPONSES[1].byKit.get(kit),layout=name==null?null:STATES.get(name);
        if(layout==null){count(dropped,"occurrence:type "+(name==null?kit:name));return false;}
        in.putShort(at,(short)(int)RESPONSES[1].rust.get(name));
        skip(in,layout);
        return true;
    }
}
