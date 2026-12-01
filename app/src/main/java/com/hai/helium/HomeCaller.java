package com.hai.helium;

/** Validates the package list for a Binder UID and the requested user. */
final class HomeCaller {
    private HomeCaller() {}

    static String resolve(String[] uidPackages, String resolvedHome) {
        if (resolvedHome == null || uidPackages == null || uidPackages.length != 1) {
            return null;
        }
        return resolvedHome.equals(uidPackages[0]) ? resolvedHome : null;
    }

    static boolean matches(int callingUid, int homeUid, int configUser, Integer requestedUser) {
        return callingUid == homeUid && requestedUser != null && requestedUser == configUser;
    }
}
