package com.theorem;

import com.theorem.i18n.I18n;
import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class Theorem implements ModInitializer {

    public static final String MOD_ID = "theorem";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        LOGGER.info(I18n.get("app.loaded"));
    }
}
