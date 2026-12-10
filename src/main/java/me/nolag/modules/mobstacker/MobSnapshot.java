package me.nolag.modules.mobstacker;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.DyeColor;
import org.bukkit.Registry;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.Breedable;
import org.bukkit.entity.Chicken;
import org.bukkit.entity.Cow;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Sheep;
import org.bukkit.entity.Slime;
import org.bukkit.entity.Zombie;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;

import java.util.Map;
import java.util.Set;

final class MobSnapshot {
    private final int age;
    private final boolean ageable;
    private final boolean ageLocked;
    private final DyeColor sheepColor;
    private final Boolean sheepSheared;
    private final Integer slimeSize;
    private final Boolean creeperPowered;
    private final Integer creeperMaxFuseTicks;
    private final Integer creeperExplosionRadius;
    private final Boolean zombieBaby;
    private final Boolean zombieCanBreakDoors;
    private final Boolean zombieBurnInDay;
    private final boolean leftHanded;
    private final boolean canPickupItems;
    private final boolean removeWhenFarAway;
    private final int maximumNoDamageTicks;
    private final int maximumAir;
    private final Chicken.Variant chickenVariant;
    private final Integer chickenEggTime;
    private final Cow.Variant cowVariant;
    private final Pig.Variant pigVariant;
    private final boolean ai;
    private final boolean silent;
    private final boolean glowing;
    private final boolean gravity;
    private final boolean invulnerable;
    private final double absorption;
    private final ItemStack mainHand;
    private final float mainHandDropChance;
    final double stackHealth;
    private final Map<Attribute, AttributeSnapshot> attributes;
    final String originalName;
    final boolean originalNameVisible;

    MobSnapshot(LivingEntity source, Map<Attribute, AttributeSnapshot> attributes,
                        double stackHealth, String originalName, boolean originalNameVisible) {
        this.ageable = source instanceof Ageable;
        this.age = source instanceof Ageable ageableEntity ? ageableEntity.getAge() : 0;
        this.ageLocked = source instanceof Breedable breedable && breedable.getAgeLock();
        this.sheepColor = source instanceof Sheep sheep ? sheep.getColor() : null;
        this.sheepSheared = source instanceof Sheep sheep ? sheep.isSheared() : null;
        this.slimeSize = source instanceof Slime slime ? slime.getSize() : null;
        this.creeperPowered = source instanceof Creeper creeper ? creeper.isPowered() : null;
        this.creeperMaxFuseTicks = source instanceof Creeper creeper ? creeper.getMaxFuseTicks() : null;
        this.creeperExplosionRadius = source instanceof Creeper creeper ? creeper.getExplosionRadius() : null;
        this.zombieBaby = source instanceof Zombie zombie ? zombie.isBaby() : null;
        this.zombieCanBreakDoors = source instanceof Zombie zombie ? zombie.canBreakDoors() : null;
        this.zombieBurnInDay = source instanceof Zombie zombie ? zombie.shouldBurnInDay() : null;
        this.leftHanded = source instanceof Mob mob && mob.isLeftHanded();
        this.canPickupItems = source.getCanPickupItems();
        this.removeWhenFarAway = source.getRemoveWhenFarAway();
        this.maximumNoDamageTicks = source.getMaximumNoDamageTicks();
        this.maximumAir = source.getMaximumAir();
        this.chickenVariant = source instanceof Chicken chicken ? chicken.getVariant() : null;
        this.chickenEggTime = source instanceof Chicken chicken ? chicken.getEggLayTime() : null;
        this.cowVariant = source instanceof Cow cow ? cow.getVariant() : null;
        this.pigVariant = source instanceof Pig pig ? pig.getVariant() : null;
        this.ai = source.hasAI();
        this.silent = source.isSilent();
        this.glowing = source.isGlowing();
        this.gravity = source.hasGravity();
        this.invulnerable = source.isInvulnerable();
        this.absorption = source.getAbsorptionAmount();
        EntityEquipment equipment = source.getEquipment();
        ItemStack heldMainHand = equipment != null ? equipment.getItemInMainHand() : null;
        this.mainHand = (heldMainHand != null && !heldMainHand.getType().isAir())
                ? heldMainHand.clone()
                : null;
        this.mainHandDropChance = equipment != null ? equipment.getItemInMainHandDropChance() : 0.085F;
        this.stackHealth = stackHealth;
        this.attributes = Map.copyOf(attributes);
        this.originalName = originalName;
        this.originalNameVisible = originalNameVisible;
    }

    void apply(LivingEntity target) {
        if (ageable && target instanceof Ageable targetAge) {
            targetAge.setAge(age);
        }
        if (target instanceof Breedable targetBreedable) {
            targetBreedable.setAgeLock(ageLocked);
        }
        if (sheepColor != null && target instanceof Sheep targetSheep) {
            targetSheep.setColor(sheepColor);
            targetSheep.setSheared(Boolean.TRUE.equals(sheepSheared));
        }
        if (slimeSize != null && target instanceof Slime targetSlime) {
            targetSlime.setSize(slimeSize);
        }
        if (target instanceof Creeper targetCreeper) {
            if (creeperPowered != null) targetCreeper.setPowered(creeperPowered);
            if (creeperMaxFuseTicks != null) targetCreeper.setMaxFuseTicks(creeperMaxFuseTicks);
            if (creeperExplosionRadius != null) targetCreeper.setExplosionRadius(creeperExplosionRadius);
        }
        if (target instanceof Zombie targetZombie) {
            if (zombieBaby != null) targetZombie.setBaby(zombieBaby);
            if (zombieCanBreakDoors != null) targetZombie.setCanBreakDoors(zombieCanBreakDoors);
            if (zombieBurnInDay != null) targetZombie.setShouldBurnInDay(zombieBurnInDay);
        }
        if (target instanceof Mob targetMob) {
            targetMob.setLeftHanded(leftHanded);
        }
        if (target instanceof Chicken targetChicken) {
            if (chickenVariant != null) targetChicken.setVariant(chickenVariant);
            if (chickenEggTime != null) targetChicken.setEggLayTime(chickenEggTime);
        }
        if (cowVariant != null && target instanceof Cow targetCow) {
            targetCow.setVariant(cowVariant);
        }
        if (pigVariant != null && target instanceof Pig targetPig) {
            targetPig.setVariant(pigVariant);
        }

        if (mainHand != null) {
            EntityEquipment targetEquipment = target.getEquipment();
            if (targetEquipment != null) {
                targetEquipment.setItemInMainHand(mainHand.clone());
                if (target instanceof Mob) {
                    targetEquipment.setItemInMainHandDropChance(mainHandDropChance);
                }
            }
        }

        applyCommonAndHealth(target, ai, canPickupItems, removeWhenFarAway,
                maximumNoDamageTicks, maximumAir,
                silent, glowing, gravity, invulnerable, absorption,
                originalName, originalNameVisible, stackHealth, attributes);
    }

    private static void applyCommonAndHealth(LivingEntity target, boolean ai, boolean canPickupItems,
                                             boolean removeWhenFarAway, int maximumNoDamageTicks,
                                             int maximumAir,
                                             boolean silent, boolean glowing, boolean gravity, boolean invulnerable,
                                             double absorption, String originalName,
                                             boolean originalNameVisible, double stackHealth,
                                             Map<Attribute, AttributeSnapshot> attributes) {
        target.setAI(ai);
        target.setCanPickupItems(canPickupItems);
        target.setRemoveWhenFarAway(removeWhenFarAway);
        target.setMaximumNoDamageTicks(maximumNoDamageTicks);
        target.setMaximumAir(maximumAir);
        target.setSilent(silent);
        target.setGlowing(glowing);
        target.setGravity(gravity);
        target.setInvulnerable(invulnerable);
        target.setAbsorptionAmount(absorption);
        target.customName(deserializeName(originalName));
        target.setCustomNameVisible(originalName != null && originalNameVisible);

        if (attributes != null) {
            for (Map.Entry<Attribute, AttributeSnapshot> entry : attributes.entrySet()) {
                AttributeInstance instance = target.getAttribute(entry.getKey());
                if (instance == null) continue;
                AttributeSnapshot state = entry.getValue();
                applyAttributeState(instance, state.baseValue(), state.modifiers());
            }
        }
        double maxHealth = resolveMaxHealth(target);
        double restoredHealth = (Double.isFinite(stackHealth) && stackHealth > 0.0D) ? stackHealth : maxHealth;
        target.setHealth(Math.max(0.1D, Math.min(restoredHealth, maxHealth)));
    }

    static void copyAttributes(LivingEntity source, LivingEntity target) {
        for (Attribute attribute : Registry.ATTRIBUTE) {
            AttributeInstance sourceAttribute = source.getAttribute(attribute);
            AttributeInstance targetAttribute = target.getAttribute(attribute);
            if (sourceAttribute == null || targetAttribute == null) {
                continue;
            }
            applyAttributeState(targetAttribute, sourceAttribute.getBaseValue(),
                    Set.copyOf(sourceAttribute.getModifiers()));
        }
    }

    private static void applyAttributeState(AttributeInstance targetAttribute, double baseValue,
                                            Set<AttributeModifier> desiredModifiers) {
        targetAttribute.setBaseValue(baseValue);
        for (AttributeModifier current : Set.copyOf(targetAttribute.getModifiers())) {
            if (!desiredModifiers.contains(current)) {
                targetAttribute.removeModifier(current);
            }
        }
        for (AttributeModifier modifier : desiredModifiers) {
            if (!targetAttribute.getModifiers().contains(modifier)) {
                targetAttribute.addModifier(modifier);
            }
        }
    }

    static double resolveMaxHealth(LivingEntity entity) {
        AttributeInstance maxHealthAttr = entity.getAttribute(Attribute.MAX_HEALTH);
        double maxHealth = maxHealthAttr != null ? maxHealthAttr.getValue() : 20.0D;
        return Double.isFinite(maxHealth) && maxHealth > 0.0D ? maxHealth : 20.0D;
    }

    static String serializeName(Component component) {
        return component == null ? null : GsonComponentSerializer.gson().serialize(component);
    }

    static Component deserializeName(String serialized) {
        if (serialized == null || serialized.isEmpty()) {
            return null;
        }
        char first = serialized.charAt(0);
        if (first == '{' || first == '"' || first == '[') {
            try {
                return GsonComponentSerializer.gson().deserialize(serialized);
            } catch (RuntimeException ignored) {
            }
        }
        return LegacyComponentSerializer.legacySection().deserialize(serialized);
    }
}

record AttributeSnapshot(double baseValue, Set<AttributeModifier> modifiers) {
}
