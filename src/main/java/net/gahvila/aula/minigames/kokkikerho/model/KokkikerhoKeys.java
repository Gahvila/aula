package net.gahvila.aula.minigames.kokkikerho.model;

import net.minestom.server.tag.Tag;

/**
 * Minestom Tags for Kokkikerho items and managed entities.
 */
public final class KokkikerhoKeys {

    public static final String NAMESPACE = "kokkikerho";

    public static final Tag<String> ITEM_ID = Tag.String(NAMESPACE + ":item_id");
    public static final Tag<String> INGREDIENT_ID = Tag.String(NAMESPACE + ":ingredient_id");
    public static final Tag<String> STATE = Tag.String(NAMESPACE + ":state");
    public static final Tag<String> DISH_ID = Tag.String(NAMESPACE + ":dish_id");
    public static final Tag<Byte> MATCH_ITEM = Tag.Byte(NAMESPACE + ":match_item");
    public static final Tag<Byte> ORDER_SLIP = Tag.Byte(NAMESPACE + ":order_slip");
    public static final Tag<Byte> ORDER_MAP = Tag.Byte(NAMESPACE + ":order_map");
    public static final Tag<Byte> LEAVE_ITEM = Tag.Byte(NAMESPACE + ":leave_item");
    public static final Tag<Byte> MANAGED_ENTITY = Tag.Byte(NAMESPACE + ":managed_entity");
    public static final Tag<Byte> CUSTOMER_NPC = Tag.Byte(NAMESPACE + ":customer_npc");
    public static final Tag<String> TABLE_ID = Tag.String(NAMESPACE + ":table_id");

    private KokkikerhoKeys() {
    }
}
