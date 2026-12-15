package org.telegram.ui.Components;

/** Fragment-owned expansion state; switching identity must never reuse another account's state. */
public final class SettingsSectionState {
    private int account = -1;
    private long owner;
    private boolean premiumExpanded, helpExpanded;

    public void selectAccount(int account, long owner) {
        if (this.account == account && this.owner == owner)
            return;
        this.account = account;
        this.owner = owner;
        premiumExpanded = false;
        helpExpanded = false;
    }

    public boolean isPremiumExpanded() {
        return premiumExpanded;
    }

    public boolean isHelpExpanded() {
        return helpExpanded;
    }

    public void togglePremium() {
        premiumExpanded = !premiumExpanded;
    }

    public void toggleHelp() {
        helpExpanded = !helpExpanded;
    }

    public void restore(boolean premiumExpanded, boolean helpExpanded) {
        this.premiumExpanded = premiumExpanded;
        this.helpExpanded = helpExpanded;
    }

    public static boolean showMembership(boolean featuresAvailable, boolean alreadySubscribed) {
        return featuresAvailable || alreadySubscribed;
    }

    public static boolean showStars(boolean purchaseAvailable, boolean balanceAvailable, boolean hasTransactions) {
        return purchaseAvailable || balanceAvailable || hasTransactions;
    }
}
