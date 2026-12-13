package com.player2.playerengine.player2api;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.retrieval.*;
import com.player2.playerengine.retrieval.locale.CommandLocaleNormalizationProfiles;
import com.player2.playerengine.retrieval.locale.LocalizedAliasIndex;
import com.player2.playerengine.retrieval.locale.ProductionLocaleCatalogLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/** Offline observations through production retrieval, rendering and the final message envelope. */
public final class RetrievalProbeReplaySelfTest {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static final String RESOURCE = "data/playerengine/command_retrieval/v2/";
    private static final String SOURCE = "common/src/main/java/com/player2/playerengine/player2api/"
            + "RetrievalProbeReplaySelfTest.java";
    private static final int TOP_K = 12;
    private static final List<String> PACKS = List.of("fr_fr", "es_es", "de_de", "ru_ru", "zh_cn", "ar_sa");
    private static final List<String> FIXTURES = List.of("retrieval-positive.json", "sugarcane-retrieval.json",
            "retrieval-ambiguity.json", "retrieval-wrong-locale.json", "parameter-only.json");
    private static final String PRIOR_USER = "Please help with ordinary survival tasks.";
    private static final String PRIOR_ASSISTANT = "Ready.";

    // Frozen before retrieval/pack/command changes. Keep core/survey/M2 separate in the report.
    private static final String PROBES_JSON = """
        [
          {"id":"core-001","group":"core","locale":"de_de","query":"schneide holz","expected":["get"],"expectation":"exposed","intentReason":"Obtain wood by cutting trees."},
          {"id":"core-002","group":"core","locale":"ru_ru","query":"срежь дерево","expected":["get"],"expectation":"exposed","intentReason":"Obtain wood by cutting a tree."},
          {"id":"core-003","group":"core","locale":"fr_fr","query":"coupe du bois","expected":["get"],"expectation":"exposed","intentReason":"Obtain wood."},
          {"id":"core-004","group":"core","locale":"fr_fr","query":"helveta coupe du bois stp","expected":["get"],"expectation":"exposed","intentReason":"Named companion is asked to obtain wood."},
          {"id":"core-005","group":"core","locale":"fr_fr","query":"sally coupe du bois stp","expected":["get"],"expectation":"exposed","intentReason":"Named companion is asked to obtain wood."},
          {"id":"core-006","group":"core","locale":"fr_fr","query":"récolte les cultures mûres","expected":["harvest_farm"],"expectation":"strong","intentReason":"Harvest mature farm crops."},
          {"id":"core-007","group":"core","locale":"fr_fr","query":"helveta mange un peu","expected":["eat_food"],"expectation":"strong","intentReason":"Companion should eat."},
          {"id":"core-008","group":"core","locale":"fr_fr","query":"mange quelque chose","expected":["eat_food"],"expectation":"strong","intentReason":"Unchanged exact eat_food alias."},
          {"id":"core-009","group":"core","locale":"es_es","query":"come algo","expected":["eat_food"],"expectation":"strong","intentReason":"Unchanged exact eat_food alias."},
          {"id":"core-010","group":"core","locale":"de_de","query":"iss etwas","expected":["eat_food"],"expectation":"strong","intentReason":"Unchanged exact eat_food alias."},
          {"id":"core-011","group":"core","locale":"ru_ru","query":"поешь что-нибудь","expected":["eat_food"],"expectation":"strong","intentReason":"Unchanged exact eat_food alias."},
          {"id":"core-012","group":"core","locale":"zh_cn","query":"饿了就吃东西","expected":["eat_food"],"expectation":"strong","intentReason":"Unchanged exact eat_food alias."},
          {"id":"core-013","group":"core","locale":"ar_sa","query":"كل شيئًا","expected":["eat_food"],"expectation":"strong","intentReason":"Unchanged exact eat_food alias."},
          {"id":"core-014","group":"core","locale":"fr_fr","query":"maria et mina couper du bois svp","expected":["get"],"expectation":"full","intentReason":"Unchanged localeAndLearnedBoundaries weak/no-hit request."},
          {"id":"core-015","group":"core","locale":"fr_fr","query":"mina maria couper avec les main","expected":["get"],"expectation":"full","intentReason":"Unchanged localeAndLearnedBoundaries weak/no-hit request."},
          {"id":"core-016","group":"core","locale":"fr_fr","query":"oui mina coupon du bois","expected":["get"],"expectation":"full","intentReason":"Unchanged localeAndLearnedBoundaries weak/no-hit request."},
          {"id":"core-017","group":"core","locale":"fr_fr","query":"couper du bois","expected":["get"],"expectation":"full","intentReason":"Unchanged localeAndLearnedBoundaries weak/no-hit request."},
          {"id":"survey-001","group":"survey","locale":"fr_fr","query":"abats un chêne","expected":["get"],"expectation":"exposed","intentReason":"Cut a tree to obtain logs."},
          {"id":"survey-002","group":"survey","locale":"fr_fr","query":"Ellie, abats un chêne près de la maison et rapporte du bois pour nos outils","expected":["get"],"expectation":"exposed","intentReason":"Long named request to obtain logs."},
          {"id":"survey-003","group":"survey","locale":"fr_fr","query":"ramène du fer","expected":["get"],"expectation":"exposed","intentReason":"Obtain iron."},
          {"id":"survey-004","group":"survey","locale":"fr_fr","query":"Ellie, il nous manque du fer pour fabriquer des outils, va en chercher s'il te plaît","expected":["get"],"expectation":"exposed","intentReason":"Long named request to obtain iron."},
          {"id":"survey-005","group":"survey","locale":"fr_fr","query":"mange un peu","expected":["eat_food"],"expectation":"exposed","intentReason":"Eat now."},
          {"id":"survey-006","group":"survey","locale":"fr_fr","query":"Ellie, viens ici près de moi s'il te plaît","expected":["goto"],"expectation":"exposed","intentReason":"Move to the speaker."},
          {"id":"survey-007","group":"survey","locale":"fr_fr","query":"range les ressources dans un coffre proche","expected":["deposit"],"expectation":"exposed","intentReason":"Deposit carried resources into a nearby container."},
          {"id":"survey-008","group":"survey","locale":"fr_fr","query":"Ellie, mets cette armure avant de sortir","expected":["equip"],"expectation":"exposed","intentReason":"Equip armor."},
          {"id":"survey-009","group":"survey","locale":"fr_fr","query":"prépare des torches","expected":["get"],"expectation":"exposed","intentReason":"Obtain torches; prépare also occurs in setup_farm aliases."},
          {"id":"survey-010","group":"survey","locale":"fr_fr","query":"Ellie, prépare des torches pour éclairer la grotte","expected":["get"],"expectation":"exposed","intentReason":"Obtain torches; no farm setup requested."},
          {"id":"survey-011","group":"survey","locale":"fr_fr","query":"plante un panneau ici","expected":["place_sign"],"expectation":"exposed","intentReason":"Place a sign; plante need not mean planting a farm."},
          {"id":"survey-012","group":"survey","locale":"fr_fr","query":"reviens près de moi","expected":["goto"],"expectation":"exposed","intentReason":"Move back to speaker; reviens also occurs in stop aliases."},
          {"id":"survey-013","group":"survey","locale":"es_es","query":"tala un roble","expected":["get"],"expectation":"exposed","intentReason":"Cut a tree to obtain logs."},
          {"id":"survey-014","group":"survey","locale":"es_es","query":"Ellie, tala un roble cerca de casa y trae madera para las herramientas","expected":["get"],"expectation":"exposed","intentReason":"Long named wood-gathering request."},
          {"id":"survey-015","group":"survey","locale":"es_es","query":"trae hierro","expected":["get"],"expectation":"exposed","intentReason":"Obtain iron."},
          {"id":"survey-016","group":"survey","locale":"es_es","query":"Ellie, nos falta hierro para las herramientas, ve a buscar un poco por favor","expected":["get"],"expectation":"exposed","intentReason":"Long named iron-gathering request."},
          {"id":"survey-017","group":"survey","locale":"es_es","query":"come un poco","expected":["eat_food"],"expectation":"exposed","intentReason":"Eat now."},
          {"id":"survey-018","group":"survey","locale":"es_es","query":"Ellie, ven aquí a mi lado por favor","expected":["goto"],"expectation":"exposed","intentReason":"Move to speaker."},
          {"id":"survey-019","group":"survey","locale":"es_es","query":"guarda los recursos en un cofre cercano","expected":["deposit"],"expectation":"exposed","intentReason":"Deposit carried resources nearby."},
          {"id":"survey-020","group":"survey","locale":"es_es","query":"Ellie, equípate esta armadura antes de salir","expected":["equip"],"expectation":"exposed","intentReason":"Equip armor."},
          {"id":"survey-021","group":"survey","locale":"es_es","query":"prepara antorchas","expected":["get"],"expectation":"exposed","intentReason":"Obtain torches; prepara occurs in setup_farm aliases."},
          {"id":"survey-022","group":"survey","locale":"es_es","query":"Ellie, prepara antorchas para iluminar la cueva","expected":["get"],"expectation":"exposed","intentReason":"Obtain torches; no farm setup requested."},
          {"id":"survey-023","group":"survey","locale":"es_es","query":"planta un cartel aquí","expected":["place_sign"],"expectation":"exposed","intentReason":"Place a sign; planta need not mean planting crops."},
          {"id":"survey-024","group":"survey","locale":"es_es","query":"ponte a mi lado","expected":["goto"],"expectation":"exposed","intentReason":"Move beside speaker; ponte also occurs in equip aliases."},
          {"id":"survey-025","group":"survey","locale":"de_de","query":"fälle eine Eiche","expected":["get"],"expectation":"exposed","intentReason":"Cut an oak for logs."},
          {"id":"survey-026","group":"survey","locale":"de_de","query":"Ellie, fälle eine Eiche neben dem Haus und bring Holz für unsere Werkzeuge","expected":["get"],"expectation":"exposed","intentReason":"Long named wood-gathering request."},
          {"id":"survey-027","group":"survey","locale":"de_de","query":"bring Eisen","expected":["get"],"expectation":"exposed","intentReason":"Obtain iron."},
          {"id":"survey-028","group":"survey","locale":"de_de","query":"Ellie, uns fehlt Eisen für neue Werkzeuge, besorge bitte etwas davon","expected":["get"],"expectation":"exposed","intentReason":"Long named iron-gathering request."},
          {"id":"survey-029","group":"survey","locale":"de_de","query":"iss ein bisschen","expected":["eat_food"],"expectation":"exposed","intentReason":"Eat now."},
          {"id":"survey-030","group":"survey","locale":"de_de","query":"Ellie, komm bitte hier zu mir","expected":["goto"],"expectation":"exposed","intentReason":"Move to speaker."},
          {"id":"survey-031","group":"survey","locale":"de_de","query":"räume die Ressourcen in eine nahe Truhe","expected":["deposit"],"expectation":"exposed","intentReason":"Deposit carried resources nearby."},
          {"id":"survey-032","group":"survey","locale":"de_de","query":"Ellie, zieh diese Rüstung an, bevor wir gehen","expected":["equip"],"expectation":"exposed","intentReason":"Equip armor."},
          {"id":"survey-033","group":"survey","locale":"de_de","query":"schneide eine Eiche","expected":["get"],"expectation":"exposed","intentReason":"Obtain wood; schneide is unique to harvest_farm aliases."},
          {"id":"survey-034","group":"survey","locale":"de_de","query":"Ellie, schneide bitte Holz für unsere Werkzeuge","expected":["get"],"expectation":"exposed","intentReason":"Obtain wood; no sugar cane requested."},
          {"id":"survey-035","group":"survey","locale":"de_de","query":"nimm die Fackeln aus der Truhe","expected":["withdraw_from_storage"],"expectation":"exposed","intentReason":"Withdraw torches; nimm also occurs in eat_food aliases."},
          {"id":"survey-036","group":"survey","locale":"de_de","query":"kehre zu mir zurück","expected":["goto"],"expectation":"exposed","intentReason":"Move back to speaker; kehre also occurs in stop aliases."},
          {"id":"survey-037","group":"survey","locale":"ru_ru","query":"сруби дуб","expected":["get"],"expectation":"exposed","intentReason":"Cut an oak for logs."},
          {"id":"survey-038","group":"survey","locale":"ru_ru","query":"Элли, сруби дуб возле дома и принеси древесину для наших инструментов","expected":["get"],"expectation":"exposed","intentReason":"Long named wood-gathering request."},
          {"id":"survey-039","group":"survey","locale":"ru_ru","query":"принеси железо","expected":["get"],"expectation":"exposed","intentReason":"Obtain iron."},
          {"id":"survey-040","group":"survey","locale":"ru_ru","query":"Элли, нам не хватает железа для инструментов, добудь немного, пожалуйста","expected":["get"],"expectation":"exposed","intentReason":"Long named iron-gathering request."},
          {"id":"survey-041","group":"survey","locale":"ru_ru","query":"поешь немного","expected":["eat_food"],"expectation":"exposed","intentReason":"Eat now."},
          {"id":"survey-042","group":"survey","locale":"ru_ru","query":"Элли, подойди сюда ко мне, пожалуйста","expected":["goto"],"expectation":"exposed","intentReason":"Move to speaker."},
          {"id":"survey-043","group":"survey","locale":"ru_ru","query":"убери ресурсы в ближайший сундук","expected":["deposit"],"expectation":"exposed","intentReason":"Deposit resources; убери also occurs in harvest_farm aliases."},
          {"id":"survey-044","group":"survey","locale":"ru_ru","query":"Элли, надень эту броню перед выходом","expected":["equip"],"expectation":"exposed","intentReason":"Equip armor."},
          {"id":"survey-045","group":"survey","locale":"ru_ru","query":"срежь берёзу","expected":["get"],"expectation":"exposed","intentReason":"Obtain wood; срежь is unique to harvest_farm aliases."},
          {"id":"survey-046","group":"survey","locale":"ru_ru","query":"Элли, срежь дерево возле дома для наших инструментов","expected":["get"],"expectation":"exposed","intentReason":"Obtain wood; no sugar cane requested."},
          {"id":"survey-047","group":"survey","locale":"ru_ru","query":"подготовь факелы","expected":["get"],"expectation":"exposed","intentReason":"Obtain torches; подготовь occurs in setup_farm aliases."},
          {"id":"survey-048","group":"survey","locale":"ru_ru","query":"вернись ко мне","expected":["goto"],"expectation":"exposed","intentReason":"Move back to speaker; вернись also occurs in stop aliases."},
          {"id":"survey-049","group":"survey","locale":"zh_cn","query":"砍些木头","expected":["get"],"expectation":"exposed","intentReason":"Cut trees to obtain wood."},
          {"id":"survey-050","group":"survey","locale":"zh_cn","query":"艾莉，砍一棵房子旁边的橡树，带些木头回来做工具","expected":["get"],"expectation":"exposed","intentReason":"Long named wood-gathering request."},
          {"id":"survey-051","group":"survey","locale":"zh_cn","query":"拿些铁来","expected":["get"],"expectation":"exposed","intentReason":"Obtain iron."},
          {"id":"survey-052","group":"survey","locale":"zh_cn","query":"艾莉，我们做工具还缺铁，请帮我收集一些","expected":["get"],"expectation":"exposed","intentReason":"Long named iron-gathering request."},
          {"id":"survey-053","group":"survey","locale":"zh_cn","query":"吃点东西","expected":["eat_food"],"expectation":"exposed","intentReason":"Eat now."},
          {"id":"survey-054","group":"survey","locale":"zh_cn","query":"艾莉，请到我身边来","expected":["goto"],"expectation":"exposed","intentReason":"Move to speaker."},
          {"id":"survey-055","group":"survey","locale":"zh_cn","query":"把资源放进旁边的箱子","expected":["deposit"],"expectation":"exposed","intentReason":"Deposit carried resources nearby."},
          {"id":"survey-056","group":"survey","locale":"zh_cn","query":"艾莉，出门前穿上这件护甲","expected":["equip"],"expectation":"exposed","intentReason":"Equip armor."},
          {"id":"survey-057","group":"survey","locale":"zh_cn","query":"把地上的木头收走","expected":["pickup_drops"],"expectation":"exposed","intentReason":"Pick up dropped wood; 收走 also occurs in harvest_farm aliases."},
          {"id":"survey-058","group":"survey","locale":"zh_cn","query":"艾莉，把脚边掉落的石头收走","expected":["pickup_drops"],"expectation":"exposed","intentReason":"Pick up dropped stone; no farm harvest requested."},
          {"id":"survey-059","group":"survey","locale":"zh_cn","query":"获取地上掉落的木头","expected":["pickup_drops"],"expectation":"exposed","intentReason":"Pick up existing dropped logs; 获取 also occurs in get aliases."},
          {"id":"survey-060","group":"survey","locale":"zh_cn","query":"把门口的物品收集起来","expected":["pickup_drops"],"expectation":"exposed","intentReason":"Pick up existing dropped items; 收集 also occurs in get aliases."},
          {"id":"survey-061","group":"survey","locale":"ar_sa","query":"اقطع شجرة بلوط","expected":["get"],"expectation":"exposed","intentReason":"Cut an oak for logs."},
          {"id":"survey-062","group":"survey","locale":"ar_sa","query":"إيلي، اقطع شجرة بلوط بجانب البيت وأحضر الخشب لصنع أدواتنا","expected":["get"],"expectation":"exposed","intentReason":"Long named wood-gathering request."},
          {"id":"survey-063","group":"survey","locale":"ar_sa","query":"أحضر الحديد","expected":["get"],"expectation":"exposed","intentReason":"Obtain iron."},
          {"id":"survey-064","group":"survey","locale":"ar_sa","query":"إيلي، نحتاج إلى الحديد لصنع أدوات جديدة، احصل على بعضه من فضلك","expected":["get"],"expectation":"exposed","intentReason":"Long named iron-gathering request."},
          {"id":"survey-065","group":"survey","locale":"ar_sa","query":"تناول بعض الطعام","expected":["eat_food"],"expectation":"exposed","intentReason":"Eat now."},
          {"id":"survey-066","group":"survey","locale":"ar_sa","query":"إيلي، تعال إلى جانبي من فضلك","expected":["goto"],"expectation":"exposed","intentReason":"Move to speaker."},
          {"id":"survey-067","group":"survey","locale":"ar_sa","query":"ضع الموارد في صندوق قريب","expected":["deposit"],"expectation":"exposed","intentReason":"Deposit carried resources nearby."},
          {"id":"survey-068","group":"survey","locale":"ar_sa","query":"إيلي، ارتد هذا الدرع قبل الخروج","expected":["equip"],"expectation":"exposed","intentReason":"Equip armor."},
          {"id":"survey-069","group":"survey","locale":"ar_sa","query":"اقطف التفاح","expected":["get"],"expectation":"exposed","intentReason":"Obtain apples; اقطف also occurs in sugar-cane harvest aliases."},
          {"id":"survey-070","group":"survey","locale":"ar_sa","query":"إيلي، اقطف بعض التفاح لنا قبل الرحلة","expected":["get"],"expectation":"exposed","intentReason":"Obtain apples; no farm or sugar cane requested."},
          {"id":"survey-071","group":"survey","locale":"ar_sa","query":"تناول الفأس من الصندوق","expected":["withdraw_from_storage"],"expectation":"exposed","intentReason":"Take an axe from storage; تناول also occurs in eat_food aliases."},
          {"id":"survey-072","group":"survey","locale":"ar_sa","query":"عد إلى جانبي","expected":["goto"],"expectation":"exposed","intentReason":"Move back to speaker; عد also occurs in stop aliases."},
          {"id":"m2-live-001","group":"m2-live","locale":"en_us","query":"the chest I'm looking at","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate a live viewed container."},
          {"id":"m2-live-002","group":"m2-live","locale":"en_us","query":"the chest next to me","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate a live nearby container."},
          {"id":"m2-live-003","group":"m2-live","locale":"en_us","query":"Ellie, find the chest I'm looking at","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live viewed-container request."},
          {"id":"m2-live-004","group":"m2-live","locale":"en_us","query":"Ellie, show me the chest next to me, not a saved place","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live nearby-container request."},
          {"id":"m2-saved-001","group":"m2-saved","locale":"en_us","query":"the chest saved in EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved storage place."},
          {"id":"m2-saved-002","group":"m2-saved","locale":"en_us","query":"the places saved in EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved places."},
          {"id":"m2-saved-003","group":"m2-saved","locale":"en_us","query":"Ellie, find the chest saved in EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-storage request."},
          {"id":"m2-saved-004","group":"m2-saved","locale":"en_us","query":"Ellie, show my saved farm locations in this dimension","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-farm request."},
          {"id":"m2-live-005","group":"m2-live","locale":"fr_fr","query":"le coffre que je regarde","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live viewed container."},
          {"id":"m2-live-006","group":"m2-live","locale":"fr_fr","query":"le coffre à côté de moi","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live nearby container."},
          {"id":"m2-live-007","group":"m2-live","locale":"fr_fr","query":"Ellie, trouve le coffre que je regarde","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live viewed-container request."},
          {"id":"m2-live-008","group":"m2-live","locale":"fr_fr","query":"Ellie, montre-moi le coffre à côté de moi, pas un lieu enregistré","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live nearby-container request."},
          {"id":"m2-saved-005","group":"m2-saved","locale":"fr_fr","query":"le coffre enregistré dans EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved storage place."},
          {"id":"m2-saved-006","group":"m2-saved","locale":"fr_fr","query":"les lieux enregistrés dans EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved places."},
          {"id":"m2-saved-007","group":"m2-saved","locale":"fr_fr","query":"Ellie, trouve le coffre enregistré dans EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-storage request."},
          {"id":"m2-saved-008","group":"m2-saved","locale":"fr_fr","query":"Ellie, montre les emplacements de mes fermes enregistrées dans cette dimension","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-farm request."},
          {"id":"m2-live-009","group":"m2-live","locale":"es_es","query":"el cofre que estoy mirando","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live viewed container."},
          {"id":"m2-live-010","group":"m2-live","locale":"es_es","query":"el cofre que está a mi lado","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live nearby container."},
          {"id":"m2-live-011","group":"m2-live","locale":"es_es","query":"Ellie, encuentra el cofre que estoy mirando","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live viewed-container request."},
          {"id":"m2-live-012","group":"m2-live","locale":"es_es","query":"Ellie, muéstrame el cofre a mi lado, no un lugar guardado","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live nearby-container request."},
          {"id":"m2-saved-009","group":"m2-saved","locale":"es_es","query":"el cofre guardado en EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved storage place."},
          {"id":"m2-saved-010","group":"m2-saved","locale":"es_es","query":"los lugares guardados en EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved places."},
          {"id":"m2-saved-011","group":"m2-saved","locale":"es_es","query":"Ellie, encuentra el cofre guardado en EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-storage request."},
          {"id":"m2-saved-012","group":"m2-saved","locale":"es_es","query":"Ellie, muestra las ubicaciones de mis granjas guardadas en esta dimensión","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-farm request."},
          {"id":"m2-live-013","group":"m2-live","locale":"de_de","query":"die Truhe, die ich anschaue","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live viewed container."},
          {"id":"m2-live-014","group":"m2-live","locale":"de_de","query":"die Truhe neben mir","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live nearby container."},
          {"id":"m2-live-015","group":"m2-live","locale":"de_de","query":"Ellie, finde die Truhe, die ich anschaue","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live viewed-container request."},
          {"id":"m2-live-016","group":"m2-live","locale":"de_de","query":"Ellie, zeige mir die Truhe neben mir, keinen gespeicherten Ort","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live nearby-container request."},
          {"id":"m2-saved-013","group":"m2-saved","locale":"de_de","query":"die in EllieGPS gespeicherte Truhe","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved storage place."},
          {"id":"m2-saved-014","group":"m2-saved","locale":"de_de","query":"die in EllieGPS gespeicherten Orte","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved places."},
          {"id":"m2-saved-015","group":"m2-saved","locale":"de_de","query":"Ellie, finde die in EllieGPS gespeicherte Truhe","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-storage request."},
          {"id":"m2-saved-016","group":"m2-saved","locale":"de_de","query":"Ellie, zeige meine gespeicherten Farmstandorte in dieser Dimension","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-farm request."},
          {"id":"m2-live-017","group":"m2-live","locale":"ru_ru","query":"сундук, на который я смотрю","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live viewed container."},
          {"id":"m2-live-018","group":"m2-live","locale":"ru_ru","query":"сундук рядом со мной","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live nearby container."},
          {"id":"m2-live-019","group":"m2-live","locale":"ru_ru","query":"Элли, найди сундук, на который я смотрю","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live viewed-container request."},
          {"id":"m2-live-020","group":"m2-live","locale":"ru_ru","query":"Элли, покажи сундук рядом со мной, а не сохранённое место","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live nearby-container request."},
          {"id":"m2-saved-017","group":"m2-saved","locale":"ru_ru","query":"сундук, сохранённый в EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved storage place."},
          {"id":"m2-saved-018","group":"m2-saved","locale":"ru_ru","query":"места, сохранённые в EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved places."},
          {"id":"m2-saved-019","group":"m2-saved","locale":"ru_ru","query":"Элли, найди сундук, сохранённый в EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-storage request."},
          {"id":"m2-saved-020","group":"m2-saved","locale":"ru_ru","query":"Элли, покажи сохранённые места моих ферм в текущем измерении","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-farm request."},
          {"id":"m2-live-021","group":"m2-live","locale":"zh_cn","query":"我正看着的箱子","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live viewed container."},
          {"id":"m2-live-022","group":"m2-live","locale":"zh_cn","query":"我旁边的箱子","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live nearby container."},
          {"id":"m2-live-023","group":"m2-live","locale":"zh_cn","query":"艾莉，找到我正看着的箱子","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live viewed-container request."},
          {"id":"m2-live-024","group":"m2-live","locale":"zh_cn","query":"艾莉，给我看旁边的箱子，不是保存的地点","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live nearby-container request."},
          {"id":"m2-saved-021","group":"m2-saved","locale":"zh_cn","query":"保存在EllieGPS里的箱子","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved storage place."},
          {"id":"m2-saved-022","group":"m2-saved","locale":"zh_cn","query":"保存在EllieGPS里的地点","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved places."},
          {"id":"m2-saved-023","group":"m2-saved","locale":"zh_cn","query":"艾莉，找到保存在EllieGPS里的箱子","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-storage request."},
          {"id":"m2-saved-024","group":"m2-saved","locale":"zh_cn","query":"艾莉，显示当前维度已保存的农场位置","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-farm request."},
          {"id":"m2-live-025","group":"m2-live","locale":"ar_sa","query":"الصندوق الذي أنظر إليه","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live viewed container."},
          {"id":"m2-live-026","group":"m2-live","locale":"ar_sa","query":"الصندوق بجانبي","expected":["locate_storage"],"expectation":"exposed","intentReason":"Locate live nearby container."},
          {"id":"m2-live-027","group":"m2-live","locale":"ar_sa","query":"إيلي، اعثر على الصندوق الذي أنظر إليه","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live viewed-container request."},
          {"id":"m2-live-028","group":"m2-live","locale":"ar_sa","query":"إيلي، أرني الصندوق بجانبي وليس مكانًا محفوظًا","expected":["locate_storage"],"expectation":"exposed","intentReason":"Named live nearby-container request."},
          {"id":"m2-saved-025","group":"m2-saved","locale":"ar_sa","query":"الصندوق المحفوظ في EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved storage place."},
          {"id":"m2-saved-026","group":"m2-saved","locale":"ar_sa","query":"الأماكن المحفوظة في EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Search saved places."},
          {"id":"m2-saved-027","group":"m2-saved","locale":"ar_sa","query":"إيلي، اعثر على الصندوق المحفوظ في EllieGPS","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-storage request."},
          {"id":"m2-saved-028","group":"m2-saved","locale":"ar_sa","query":"إيلي، اعرض مواقع مزارعي المحفوظة في هذا البعد","expected":["locate_waypoints"],"expectation":"exposed","intentReason":"Named saved-farm request."}
        ]
        """.strip();

    private RetrievalProbeReplaySelfTest() {}

    public static void main(String[] args) throws Exception {
        require(Boolean.getBoolean("playerengine.selftest.offline"), "Offline transport fence is required");
        Path output = Path.of("common/build/reports/retrieval-probes/replay.json");
        // The frozen baseline is accepted; Part A now enforces every core expectation on each check.
        boolean assertCore = true;
        for (int i = 0; i < args.length; i++) {
            if ("--report".equals(args[i]) && i + 1 < args.length) output = Path.of(args[++i]);
            else if ("--assert-core".equals(args[i])) assertCore = true;
            else throw new IllegalArgumentException("Unknown replay argument: " + args[i]);
        }
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var config = Player2ServerConfigHolder.get();
        boolean priorDeep = config.isEnableDeepCheckRephrase();
        String priorCompact = System.getProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY);
        try {
            config.setEnableDeepCheckRephrase(false);
            System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, "true");
            require(config.isRagFallbackToFullList(), "Replay requires full-list fallback");
            replay(output, assertCore, priorDeep, priorCompact);
        } finally {
            config.setEnableDeepCheckRephrase(priorDeep);
            if (priorCompact == null) System.clearProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY);
            else System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, priorCompact);
        }
    }

    private static void replay(Path output, boolean assertCore, boolean priorDeep, String priorCompact)
            throws Exception {
        var catalog = ProductionLocaleCatalogLoader.load(RetrievalProbeReplaySelfTest.class.getClassLoader());
        for (String locale : PACKS) {
            require(catalog.status(locale).available(), "Pack is not AVAILABLE: " + locale
                    + "/" + catalog.status(locale).reason());
        }
        CommandExecutor executor = RagPromptStateTransitionSelfTest.liveCommands();
        ToolMetadataRegistry registry = ToolMetadataRegistry.create(SeedToolMetadata.retrievable());
        String fullBlock = RagPromptBuilder.renderFullCommandCatalog(executor).block();
        JsonObject report = metadata(catalog, priorDeep, priorCompact, assertCore);
        JsonObject reference = new JsonObject();
        reference.addProperty("note", "Full-list reference, not transmitted on a reduced row unless exposed there.");
        for (String id : List.of("locate_storage", "locate_waypoints")) {
            require(commandBlock(fullBlock, id) != null, "Missing registered M2 command: " + id);
            reference.addProperty(id, commandBlock(fullBlock, id));
        }
        report.add("fullListCommandDescriptionReference", reference);
        report.add("uniqueAliasTokenCandidates", uniqueTokens(catalog));
        JsonArray rows = new JsonArray();
        List<String> coreFailures = new ArrayList<>();
        int strongFailures = 0;
        for (JsonElement element : JsonParser.parseString(PROBES_JSON).getAsJsonArray()) {
            JsonObject row = probe(element.getAsJsonObject(), catalog, registry, executor);
            rows.add(row);
            if (row.get("strongFailure").getAsBoolean()) strongFailures++;
            if ("core".equals(row.get("group").getAsString()) && !row.get("expectationMet").getAsBoolean()) {
                coreFailures.add(row.get("id").getAsString());
            }
        }
        report.add("rows", rows);
        report.add("coreFailures", JSON.toJsonTree(coreFailures));
        report.addProperty("strongFailureCount", strongFailures);
        // Save every independent observation before optionally asserting the frozen core.
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.writeString(output, JSON.toJson(report) + "\n", StandardCharsets.UTF_8);
        Files.writeString(output.resolveSibling("replay.md"), table(rows), StandardCharsets.UTF_8);
        System.out.println("RetrievalProbeReplay rows=" + rows.size() + " strongFailures=" + strongFailures
                + " coreFailures=" + coreFailures + " assertCore=" + assertCore + " report=" + output);
        require(!assertCore || coreFailures.isEmpty(), "Frozen core failed: " + coreFailures);
    }

    private static JsonObject probe(JsonObject frozen, ProductionLocaleCatalogLoader.LoadResult catalog,
                                    ToolMetadataRegistry registry, CommandExecutor executor) {
        JsonObject row = frozen.deepCopy();
        String locale = row.get("locale").getAsString();
        String query = row.get("query").getAsString();
        LocalizedAliasIndex index = "en_us".equals(locale) ? null : catalog.index(locale);
        String packHash = index == null ? RetrievalPromptCacheKey.EMPTY_HASH : index.contentHash();
        RetrievalTurnSnapshot turn = RetrievalTurnSnapshot.available(
                new UUID(0, 1082), locale, locale, packHash,
                CanonicalCommandContracts.canonicalCommandSetHash(), 0, false);
        require("AVAILABLE".equals(turn.packStatusReason()), "Unexpected locale fallback");
        // Fresh canonical index, composed service, snapshot, cache and history on every row.
        ToolRetriever canonical = ToolRetriever.buildInMemory(registry);
        ComposedToolRetriever retriever = new ComposedToolRetriever(canonical, index, null, turn);
        require(new RetrievalPromptCache().get(turn) == null, "Replay cache was not empty");
        RetrievalResult result = retriever.retrieveWithConfidence(
                query, TOP_K, null, RetrievalConfidenceThresholds.defaults(), turn);
        RagPromptStateTransition state = RagPromptStateTransition.fromActiveResult(
                result, true, CanonicalCommandContracts.expectedLiveIds(), Set.of(), "frozen_probe")
                .render(registry, executor);
        Character character = new Character("replay", "Ellie", "Ellie", "Hello", "Direct and helpful.",
                "", new String[0]);
        ConversationHistory history = new ConversationHistory(
                Prompts.getAINPCSystemPromptNoCommandsBlock(character, "Owner"));
        history.addUserMessage(PRIOR_USER, null);
        history.addAssistantMessage(PRIOR_ASSISTANT, null);
        history.addUserMessage(query, null);
        ConversationHistory wrapped = history.copyThenWrapLatestWithStatus(
                "{}", "{}", null, Optional.empty(), Optional.of(state.pendingValidCommandsBlock()),
                Optional.empty(), Optional.empty(), Optional.empty(), state.fullCatalog());
        JsonArray request = wrapped.getCappedMessages("offline frozen retrieval replay");
        require(LogEgressGuard.retainsCommandBlock(request, state.pendingValidCommandsBlock()),
                "Final message envelope lost commands: " + row.get("id"));
        JsonObject tail = JsonParser.parseString(request.get(request.size() - 1).getAsJsonObject()
                .get("content").getAsString()).getAsJsonObject();
        String transmitted = tail.get("validCommands").getAsString();
        Set<String> exposed = transmitted.lines().filter(line -> line.matches("[a-z0-9_.-]+: .*"))
                .map(line -> line.substring(0, line.indexOf(':'))).collect(Collectors.toCollection(TreeSet::new));
        require(exposed.equals(state.activePromptToolIds()), "Rendered authority differs from transmitted commands");
        row.addProperty("packStatus", turn.packStatusReason());
        row.addProperty("packSha256", packHash);
        JsonArray hits = new JsonArray();
        for (RetrievalHit hit : result.hits()) {
            JsonObject value = new JsonObject();
            value.addProperty("id", hit.toolId());
            value.addProperty("score", hit.score());
            value.addProperty("evidence", hit.evidenceKind().name());
            value.addProperty("exactAuthority", hit.exactAuthority());
            if (index != null) value.addProperty("admittedAliasTokenCoverage",
                    index.admittedAliasTokenCoverage(index.prepareQuery(query), hit.toolId()));
            hits.add(value);
        }
        row.add("hits", hits);
        row.addProperty("weak", result.confidence().weak());
        row.addProperty("confidenceReason", result.confidence().reason());
        row.addProperty("queryTokenCoverage", result.confidence().queryTokenCoverage());
        row.addProperty("promptMode", state.mode().name());
        row.add("renderedCommandIds", JSON.toJsonTree(exposed));
        JsonObject expectedExposure = new JsonObject();
        boolean allExpected = true;
        for (JsonElement expected : row.getAsJsonArray("expected")) {
            boolean present = exposed.contains(expected.getAsString());
            expectedExposure.addProperty(expected.getAsString(), present);
            allExpected &= present;
        }
        boolean reducedStrong = !result.confidence().weak()
                && state.mode() == RagPromptStateTransition.Mode.REDUCED_SUBSET;
        row.add("expectedExposure", expectedExposure);
        row.addProperty("strongShortlist", reducedStrong && allExpected);
        row.addProperty("strongFailure", reducedStrong && !allExpected);
        row.addProperty("fullListAvailabilityOnly", state.mode() == RagPromptStateTransition.Mode.FULL_LIST);
        String expectation = row.get("expectation").getAsString();
        require(Set.of("strong", "full", "exposed").contains(expectation), "Unknown frozen expectation");
        row.addProperty("expectationMet", allExpected && switch (expectation) {
            case "strong" -> reducedStrong;
            case "full" -> state.mode() == RagPromptStateTransition.Mode.FULL_LIST;
            default -> true;
        });
        JsonObject blocks = new JsonObject();
        for (String id : List.of("locate_storage", "locate_waypoints")) {
            row.addProperty(id + "Exposed", exposed.contains(id));
            // The full rendered command block includes the live description, syntax and prompt details.
            blocks.addProperty(id, commandBlock(transmitted, id));
        }
        row.add("transmittedM2CommandBlocks", blocks);
        if (index != null) row.add("aliasWordEvidence", aliasEvidence(index, query, result.hits()));
        return row;
    }

    private static JsonObject metadata(ProductionLocaleCatalogLoader.LoadResult catalog,
                                       boolean priorDeep, String priorCompact, boolean assertCore) throws Exception {
        JsonObject report = new JsonObject();
        report.addProperty("schemaVersion", 1);
        report.addProperty("probesSha256", sha(PROBES_JSON.getBytes(StandardCharsets.UTF_8)));
        report.addProperty("sourceSha256", sha(Files.readAllBytes(Path.of(SOURCE))));
        report.addProperty("javaVersion", System.getProperty("java.version"));
        report.addProperty("topK", TOP_K);
        report.add("thresholds", JSON.toJsonTree(RetrievalConfidenceThresholds.defaults()));
        report.addProperty("fallbackToFullList", true);
        report.addProperty("deepCheck", false);
        report.addProperty("compactPrompt", true);
        report.addProperty("priorDeepCheck", priorDeep);
        report.addProperty("priorCompactPromptProperty", priorCompact);
        report.addProperty("offlineTransport", true);
        report.addProperty("learnedAliases", "null index; revision 0; no learned evidence or overlays");
        report.addProperty("freshPerProbe", "canonical index, composed service, snapshot, empty cache, history");
        report.add("fixedHistory", JSON.toJsonTree(List.of(PRIOR_USER, PRIOR_ASSISTANT)));
        report.addProperty("assertCore", assertCore);
        JsonObject hashes = new JsonObject();
        hashes.addProperty(RESOURCE + "manifest.json", resourceHash(RESOURCE + "manifest.json"));
        hashes.addProperty(RESOURCE + "canonical-intents.json", resourceHash(RESOURCE + "canonical-intents.json"));
        for (String locale : PACKS) hashes.addProperty(RESOURCE + "locales/" + locale + ".json",
                catalog.status(locale).packSha256());
        for (String fixture : FIXTURES) hashes.addProperty(RESOURCE + "fixtures/" + fixture,
                resourceHash(RESOURCE + "fixtures/" + fixture));
        report.add("runtimeResourceHashes", hashes);
        Path branch = Path.of("").toAbsolutePath().normalize();
        report.addProperty("project", branch.getFileName().toString());
        Path rootManifest = branch.resolve("../localization/command-retrieval/manifest.json").normalize();
        if (Files.exists(rootManifest)) report.addProperty("rootManifestSha256", sha(Files.readAllBytes(rootManifest)));
        Path start = branch.resolve("../implementation-evidence/zar-1072/retrieval-probes/start.json").normalize();
        if (Files.exists(start)) {
            byte[] bytes = Files.readAllBytes(start);
            report.addProperty("startCaptureSha256", sha(bytes));
            JsonObject captured = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonObject("branches").getAsJsonObject(branch.getFileName().toString());
            require(captured != null, "Start capture has no entry for this project");
            report.addProperty("recordedStartHead", captured.get("head").getAsString());
            JsonObject current = new JsonObject();
            JsonArray drift = new JsonArray();
            for (var entry : captured.getAsJsonObject("files").entrySet()) {
                Path path = branch.getParent().resolve(entry.getKey());
                String actual = Files.exists(path) ? sha(Files.readAllBytes(path)) : "MISSING";
                current.addProperty(entry.getKey(), actual);
                if (!actual.equals(entry.getValue().getAsString())) drift.add(entry.getKey());
            }
            report.add("currentCapturedInputHashes", current);
            report.add("changedSinceStart", drift);
            report.addProperty("matchesRecordedStart", drift.size() == 0);
        }
        return report;
    }

    private static JsonArray aliasEvidence(LocalizedAliasIndex index, String query, List<RetrievalHit> hits) {
        var profile = CommandLocaleNormalizationProfiles.require(index.normalizationProfileId());
        Set<String> queryTokens = new TreeSet<>(profile.tokenize(profile.normalizePrimary(query)));
        JsonArray evidence = new JsonArray();
        for (RetrievalHit hit : hits) {
            var command = index.commands().get(hit.toolId());
            if (command == null) continue;
            for (var alias : command.aliases()) {
                Set<String> forms = new LinkedHashSet<>();
                forms.add(profile.normalizePrimary(alias.text()));
                forms.addAll(profile.derivedForms(alias.text(), Set.copyOf(alias.matchForms())));
                for (String form : forms) {
                    Set<String> overlap = new TreeSet<>(profile.tokenize(form));
                    overlap.retainAll(queryTokens);
                    if (overlap.isEmpty()) continue;
                    JsonObject value = new JsonObject();
                    value.addProperty("commandId", hit.toolId());
                    value.addProperty("alias", alias.text());
                    value.addProperty("indexedForm", form);
                    value.add("overlappingTokens", JSON.toJsonTree(overlap));
                    evidence.add(value);
                }
            }
        }
        return evidence;
    }

    private static JsonObject uniqueTokens(ProductionLocaleCatalogLoader.LoadResult catalog) {
        JsonObject result = new JsonObject();
        for (String locale : PACKS) {
            var index = catalog.index(locale);
            var profile = CommandLocaleNormalizationProfiles.require(index.normalizationProfileId());
            Map<String, Set<String>> owners = new TreeMap<>();
            index.commands().forEach((id, command) -> command.aliases().forEach(alias -> {
                Set<String> forms = new LinkedHashSet<>();
                forms.add(profile.normalizePrimary(alias.text()));
                forms.addAll(profile.derivedForms(alias.text(), Set.copyOf(alias.matchForms())));
                for (String form : forms) for (String token : profile.tokenize(form)) {
                    owners.computeIfAbsent(token, unused -> new TreeSet<>()).add(id);
                }
            }));
            JsonObject unique = new JsonObject();
            owners.forEach((word, ids) -> { if (ids.size() == 1) unique.addProperty(word, ids.iterator().next()); });
            result.add(locale, unique);
        }
        return result;
    }

    private static String commandBlock(String block, String id) {
        StringBuilder result = new StringBuilder();
        boolean collecting = false;
        for (String line : block.lines().toList()) {
            if (line.matches("[a-z0-9_.-]+: .*")) {
                if (collecting) break;
                collecting = line.startsWith(id + ": ");
            }
            if (collecting) {
                if (!line.isBlank() && !line.startsWith(id + ": ") && !line.startsWith("  ")) break;
                result.append(line).append('\n');
            }
        }
        return result.isEmpty() ? null : result.toString().stripTrailing();
    }

    private static String table(JsonArray rows) {
        StringBuilder out = new StringBuilder("# Frozen production-path replay\n\n");
        for (String group : List.of("core", "survey", "m2-live", "m2-saved")) {
            for (boolean full : List.of(false, true)) {
                out.append("## ").append(group).append(full ? " / full-list availability only" : " / shortlist")
                        .append("\n\n| ID | Locale | Exact request | Expected | Hits (score) | Weak | Reason | Mode | Exposure | Storage exposed | Waypoints exposed | Meets expectation |\n")
                        .append("|---|---|---|---|---|---|---|---|---|---|---|---|\n");
                for (JsonElement element : rows) {
                    JsonObject row = element.getAsJsonObject();
                    if (!group.equals(row.get("group").getAsString())
                            || full != row.get("fullListAvailabilityOnly").getAsBoolean()) continue;
                    List<String> hits = new ArrayList<>();
                    for (JsonElement hit : row.getAsJsonArray("hits")) hits.add(hit.getAsJsonObject().get("id")
                            .getAsString() + ":" + hit.getAsJsonObject().get("score").getAsString());
                    out.append("| ").append(row.get("id").getAsString()).append(" | ")
                            .append(row.get("locale").getAsString()).append(" | ")
                            .append(row.get("query").getAsString().replace("|", "\\|")).append(" | ")
                            .append(row.get("expected")).append(" | ").append(String.join(", ", hits)).append(" | ")
                            .append(row.get("weak")).append(" | ").append(row.get("confidenceReason").getAsString())
                            .append(" | ").append(row.get("promptMode").getAsString()).append(" | ")
                            .append(row.get("expectedExposure")).append(" | ")
                            .append(row.get("locate_storageExposed")).append(" | ")
                            .append(row.get("locate_waypointsExposed")).append(" | ")
                            .append(row.get("expectationMet"))
                            .append(" |\n");
                }
                out.append('\n');
            }
        }
        return out.toString();
    }

    private static String resourceHash(String name) throws Exception {
        try (InputStream input = RetrievalProbeReplaySelfTest.class.getClassLoader().getResourceAsStream(name)) {
            if (input == null) throw new IOException("Missing runtime resource: " + name);
            return sha(input.readAllBytes());
        }
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
