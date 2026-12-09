package com.easyshell.server.model.dto;

import com.easyshell.server.common.exception.BusinessException;

import java.util.Set;

/** Null selects the asset type's default for that field. */
public record InventoryAppearance(String icon, String color) {
    private static final Set<String> ICONS = Set.of(
            "server", "vm", "bare-metal", "cloud", "container", "windows", "apple",
            "database", "network", "region", "edge", "storage", "gateway", "firewall", "backup",
            "application", "web", "api", "cache", "queue", "worker", "monitoring", "terminal", "development", "security");
    private static final Set<String> COLORS = Set.of("slate", "blue", "teal", "amber", "violet", "rose");

    public InventoryAppearance validated() {
        if ((icon != null && !ICONS.contains(icon)) || (color != null && !COLORS.contains(color))) {
            throw new BusinessException(400, "INVENTORY_APPEARANCE_INVALID", "Unknown asset icon or color");
        }
        return this;
    }

    public static InventoryAppearance fromStored(String icon, String color) {
        return new InventoryAppearance(icon != null && ICONS.contains(icon) ? icon : null,
                color != null && COLORS.contains(color) ? color : null);
    }

    public boolean usesDefaults() { return icon == null && color == null; }
}
