package org.openhab.binding.rainbird.internal;

import static org.openhab.binding.rainbird.internal.RainbirdBindingConstants.BRIDGE_TYPE_UID;

import java.util.Objects;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.rainbird.internal.handler.RainbirdBridgeHandler;
import org.openhab.core.i18n.LocaleProvider;
import org.openhab.core.i18n.TranslationProvider;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.binding.BaseThingHandlerFactory;
import org.openhab.core.thing.binding.ThingHandler;
import org.openhab.core.thing.binding.ThingHandlerFactory;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;

/**
 * Erstellt die passenden Handler für Bridge/Things.
 */
@Component(service = ThingHandlerFactory.class)
@NonNullByDefault
public class RainbirdHandlerFactory extends BaseThingHandlerFactory {

    private static final Set<ThingTypeUID> SUPPORTED_THING_TYPES = Objects.requireNonNull(Set.of(BRIDGE_TYPE_UID));

    private final TranslationProvider i18nProvider;
    private final LocaleProvider localeProvider;

    @Activate
    public RainbirdHandlerFactory(@Reference TranslationProvider i18nProvider,
            @Reference LocaleProvider localeProvider) {
        this.i18nProvider = i18nProvider;
        this.localeProvider = localeProvider;
    }

    @Override
    @Activate
    protected void activate(ComponentContext componentContext) {
        super.activate(componentContext);
    }

    @Override
    @Deactivate
    protected void deactivate(ComponentContext componentContext) {
        super.deactivate(componentContext);
    }

    @Override
    public boolean supportsThingType(ThingTypeUID thingTypeUID) {
        return SUPPORTED_THING_TYPES.contains(thingTypeUID);
    }

    @Override
    protected @Nullable ThingHandler createHandler(Thing thing) {
        ThingTypeUID type = thing.getThingTypeUID();

        if (BRIDGE_TYPE_UID.equals(type)) {
            BundleContext ctx = getBundleContext();
            Bundle bundle = ctx != null ? ctx.getBundle() : null;
            return new RainbirdBridgeHandler((Bridge) thing, i18nProvider, localeProvider, bundle);
        }

        return null;
    }
}
