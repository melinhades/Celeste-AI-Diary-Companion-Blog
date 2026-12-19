package com.mszlu.blog.service.diarychat;

public final class CompanionPreference {
    private CompanionPreference() {}

    public static String strategy(String mode, String intent, String fallback, boolean crisis) {
        if (crisis || "求助".equals(intent)) return fallback;
        if ("listen".equals(mode)) return "只用一两句回应具体感受，先倾听，不建议、不追问、不引入新话题。";
        if ("short".equals(mode)) return "简短回应，只说最相关的一点，最多两句。";
        return fallback;
    }
}
