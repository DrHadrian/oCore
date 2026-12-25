package de.drhadrian.oStats.health;

import de.drhadrian.oStats.stats.MilestoneService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

/** How many milestones and community goals count right now (problems in milestones.yml are on the config line). */
public final class MilestonesCheck implements HealthCheck {

    private final String namespace;
    private final MilestoneService milestones;

    public MilestonesCheck(final String namespace, final MilestoneService milestones) {
        this.namespace = namespace;
        this.milestones = milestones;
    }

    @Override
    public String id() {
        return "milestones";
    }

    @Override
    public Result run() {
        if (!this.milestones.config().enabled()) {
            return Result.ok(Component.translatable(this.namespace + ".status.milestones-off"));
        }
        return Result.ok(Component.translatable(this.namespace + ".status.milestones-value",
            Argument.string("milestones", String.valueOf(this.milestones.active().size())),
            Argument.string("goals", String.valueOf(this.milestones.activeGoals().size()))));
    }
}
