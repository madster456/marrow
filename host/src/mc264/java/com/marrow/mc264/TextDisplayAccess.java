package com.marrow.mc264;

import net.minecraft.network.chat.Component;

/**
 * Zero-reflection accessor interface woven onto
 * {@code net.minecraft.world.entity.Display$TextDisplay} on the client by {@code Mc264Hooks} to
 * invoke its private {@code getText()} method directly (including before the first client tick or
 * while ticks are frozen). Contains zero {@code net.minecraft.client.*} imports.
 */
public interface TextDisplayAccess {
    /** Invokes private {@code Display.TextDisplay.getText()}. */
    Component marrow$getText();
}
