package com.easyshell.server.ai.knowledge;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeTermsTest {
    @Test
    void keepsPathsHostsAndVersionsWholeAndRequiresAllExactTerms() {
        var terms = new KnowledgeTerms("//Opt/apps__v2.3/ db-01@prod:443... retry");
        assertThat(terms.requiredIdentifier()).isEqualTo("/opt/apps__v2.3");
        assertThat(terms.score("", "", "", "/opt/apps__v2.3 db-01@prod:4430 retry")).isNull();
        assertThat(terms.score("", "", "", "opt/apps__v2.3 db-01@prod:443")).isNull();
        var match = terms.score("", "", "", "retry /opt/apps__v2.3 db-01@prod:443");
        assertThat(match.matched()).containsExactly("/opt/apps__v2.3", "db-01@prod:443", "retry");
        assertThat(match.score()).isEqualTo(27);
    }

    @Test
    void preservesMixedScriptRunsHanPairsAndAliasWeights() {
        var terms = new KnowledgeTerms("网关５０２ ÉTÉ٣БЖ ᛮ௰ 𠀀山河湖海 k8s");
        assertThat(terms.requiredIdentifier()).isEqualTo("502");
        var match = terms.score("", "", "", "gateway 502 été٣бж ᛮ௰ 𠀀山 kubernetes");
        assertThat(match.matched()).containsExactly("502", "gateway", "été٣бж", "ᛮ௰", "kubernetes", "𠀀山");
        assertThat(match.score()).isEqualTo(25);
    }

    @Test
    void skipsSingleCodePointsAndKeepsPlainWordsOptional() {
        assertThat(new KnowledgeTerms("𠀀 β x / -").score("", "", "", "𠀀 β x / -")).isNull();
        var terms = new KnowledgeTerms("alpha beta");
        assertThat(terms.requiredIdentifier()).isNull();
        assertThat(terms.score("", "", "", "beta").matched()).containsExactly("beta");
    }

    @Test
    void handlesLongOverlappingWordAndSeparatorRunsWithAnInvalidSuffix() {
        String id = "a_".repeat(20_000) + ".__-".repeat(10_000) + "_";
        var terms = new KnowledgeTerms(id + "/".repeat(20_000) + "!");
        assertThat(terms.requiredIdentifier()).isEqualTo(id);
        assertThat(terms.score("", "", "", id).score()).isEqualTo(12);
    }
}
