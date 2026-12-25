package de.drhadrian.oRadial.menu;

/** A point or direction in the world; plain maths, so the layout can be tested without a server. */
public record Vec3(double x, double y, double z) {

    public static final Vec3 UP = new Vec3(0, 1, 0);

    public Vec3 plus(final Vec3 other) {
        return new Vec3(this.x + other.x, this.y + other.y, this.z + other.z);
    }

    public Vec3 minus(final Vec3 other) {
        return new Vec3(this.x - other.x, this.y - other.y, this.z - other.z);
    }

    public Vec3 times(final double factor) {
        return new Vec3(this.x * factor, this.y * factor, this.z * factor);
    }

    public double dot(final Vec3 other) {
        return this.x * other.x + this.y * other.y + this.z * other.z;
    }

    public double length() {
        return Math.sqrt(this.dot(this));
    }

    public double distance(final Vec3 other) {
        return this.minus(other).length();
    }

    /** This vector with length 1; {@code fallback} when it has (almost) no length. */
    public Vec3 normalized(final Vec3 fallback) {
        final double length = this.length();
        return length < 1.0E-6 ? fallback : this.times(1.0 / length);
    }
}
