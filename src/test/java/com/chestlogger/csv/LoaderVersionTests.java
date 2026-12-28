package com.chestlogger.csv;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;

/** Use Loader itself: SemVer build suffixes cannot constrain the Minecraft target. */
public final class LoaderVersionTests {
    public static void main(String[] args) throws Exception {
        check(Version.parse("0.161.0+26.2").compareTo(Version.parse("0.161.0+26.3")) == 0,
                "Loader ignores the API build suffix");
        check(VersionPredicate.parse(">=0.164.0").test(Version.parse("0.164.0+26.3")), "26.3 API accepted");
        check(!VersionPredicate.parse(">=0.164.0").test(Version.parse("0.161.0+26.3")), "Older API rejected");
        check(VersionPredicate.parse(">=0.154.2").test(Version.parse("0.154.2+26.2")), "26.2 baseline accepted");
        check(VersionPredicate.parse(">=0.169.4").test(Version.parse("0.169.4+26.4")), "26.4 API accepted");
        check(VersionPredicate.parse(">=0.170.1").test(Version.parse("0.170.1+26.4.1")), "26.4.1 API accepted");
        String[] targets = {"26.2", "26.3", "26.4", "26.4.1"};
        for (String target : targets) {
            var predicate = VersionPredicate.parse(target);
            for (String game : targets) {
                check(predicate.test(Version.parse(game)) == target.equals(game),
                        "Minecraft " + target + " dependency must match exactly when loading " + game);
            }
            check(!predicate.test(Version.parse(target + "-rc-1")), "Release candidate rejected");
        }
        System.out.println("Fabric Loader version predicates passed");
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
