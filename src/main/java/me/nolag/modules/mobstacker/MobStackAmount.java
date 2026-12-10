package me.nolag.modules.mobstacker;

final class MobStackAmount {
    private MobStackAmount() {
    }

    static int normalize(int amount) {
        return Math.max(1, Math.min(1_000_000, amount));
    }
}
