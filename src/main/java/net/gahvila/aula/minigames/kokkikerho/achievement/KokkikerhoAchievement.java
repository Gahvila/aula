package net.gahvila.aula.minigames.kokkikerho.achievement;

import net.gahvila.gahvilacore.i18n.Language;
import net.minestom.server.advancements.FrameType;
import net.minestom.server.item.Material;

/**
 * The 10 Kokkikerho achievements backed by SQLite and displayed via Minestom advancement toasts.
 */
public enum KokkikerhoAchievement {

    ENSIMMAINEN_ANNOS(
            "ensimmainen_annos",
            "Mestarikokin alku",
            "Toimita ensimmäinen onnistunut annos asiakkaalle.",
            "Master Chef's First Step",
            "Deliver your first successful meal to a customer.",
            Material.RABBIT_STEW,
            FrameType.TASK
    ),
    VIISI_ANNOSTA(
            "viisi_annosta",
            "Vakioasiakkaan suosikki",
            "Toimita yhteensä 5 annosta Kokkikerhossa.",
            "Regular's Favorite",
            "Deliver a total of 5 meals in Kokkikerho.",
            Material.GOLD_INGOT,
            FrameType.GOAL
    ),
    KAIKKI_RESEPTIT(
            "kaikki_reseptit",
            "Täydellinen ruokalista",
            "Toimita kaikki 5 perusannosta vähintään kerran.",
            "Complete Menu",
            "Deliver all 5 base dishes at least once.",
            Material.WRITABLE_BOOK,
            FrameType.CHALLENGE
    ),
    PIKATOIMITUS(
            "pikatoimitus",
            "Salama keittiössä",
            "Toimita tilaus, kun aikaa on jäljellä vähintään 25 sekuntia.",
            "Kitchen Lightning",
            "Deliver an order with at least 25 seconds remaining.",
            Material.FEATHER,
            FrameType.CHALLENGE
    ),
    VIIME_SEKUNNILLA(
            "viime_sekunnilla",
            "Viime hetken pelastus",
            "Toimita tilaus viimeisten 5 sekunnin aikana.",
            "Last-Second Save",
            "Deliver an order within the final 5 seconds.",
            Material.CLOCK,
            FrameType.GOAL
    ),
    PALANUT_RUOKA(
            "palanut_ruoka",
            "Savuhälytin soi!",
            "Polta ruoka pilalle keittiöasemalla.",
            "Smoke Alarm!",
            "Burn a dish at a cooking station.",
            Material.CHARCOAL,
            FrameType.TASK
    ),
    SILPPURI(
            "silppuri",
            "Veitsivirtuoosi",
            "Pilko yhteensä 25 raaka-ainetta leikkuulaudalla.",
            "Knife Virtuoso",
            "Chop a total of 25 ingredients on a cutting board.",
            Material.IRON_SWORD,
            FrameType.TASK
    ),
    YHTEISPELI(
            "yhteispeli",
            "Tiimityö on valttia",
            "Toimita tilaus yhdessä vähintään yhden muun kokin kanssa.",
            "Teamwork Pays Off",
            "Deliver an order together with at least one other chef.",
            Material.CAKE,
            FrameType.GOAL
    ),
    KOKOONPANO_MESTARI(
            "kokoonpano_mestari",
            "Reseptikirjan nero",
            "Kokoa valmis annos kokoonpanopöydässä.",
            "Recipe Book Genius",
            "Assemble a finished meal at the assembly table.",
            Material.CRAFTING_TABLE,
            FrameType.TASK
    ),
    VAARA_POYTA(
            "vaara_poyta",
            "Osoite hukassa",
            "Yritä toimittaa tilaus väärään pöytään.",
            "Wrong Address",
            "Try delivering an order to the wrong table.",
            Material.OAK_SIGN,
            FrameType.TASK
    );

    private final String id;
    private final String titleFi;
    private final String descriptionFi;
    private final String titleEn;
    private final String descriptionEn;
    private final Material icon;
    private final FrameType frameType;

    KokkikerhoAchievement(
            String id,
            String titleFi,
            String descriptionFi,
            String titleEn,
            String descriptionEn,
            Material icon,
            FrameType frameType
    ) {
        this.id = id;
        this.titleFi = titleFi;
        this.descriptionFi = descriptionFi;
        this.titleEn = titleEn;
        this.descriptionEn = descriptionEn;
        this.icon = icon;
        this.frameType = frameType;
    }

    public String getId() {
        return id;
    }

    public String getTitle() {
        return titleFi;
    }

    public String getTitle(Language lang) {
        return lang == Language.EN ? titleEn : titleFi;
    }

    public String getDescription() {
        return descriptionFi;
    }

    public String getDescription(Language lang) {
        return lang == Language.EN ? descriptionEn : descriptionFi;
    }

    public Material getIcon() {
        return icon;
    }

    public FrameType getFrameType() {
        return frameType;
    }

    public String getAdvancementId() {
        return "kokkikerho:ach_" + id;
    }
}
