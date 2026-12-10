package rocks.pkb.plektra.core.suggestions

data class SuggestionSettings(
    val textReplacementsEnabled: Boolean = true,
    val suggestionsEnabled: Boolean = true,
    val personalizationEnabled: Boolean = true,
    /** Start words fill an empty field; without personalization they come from the bundled dictionary only. */
    val starterWordsEnabled: Boolean = true,
    val showAddWordButton: Boolean = true,
    /**
     * Confirmed uses after which an unknown word joins the user dictionary on its own; 0 is off.
     * Off here so that controllers built without the app setting never learn; the app setting
     * itself defaults to 3.
     */
    val autoLearnThreshold: Int = 0,
    /**
     * Accent-only fixes of unknown words ("tres" → "très"): auto-correction commits them and the
     * suggestions rank them first. Matching itself always ignores accents ("eco" finds "école").
     */
    val accentMatching: Boolean = true,
    val autoReplaceOnSpaceEnter: Boolean = false,
    val maxAutoReplaceDistance: Int = 1,
    val maxSuggestions: Int = 3,
    val useKeyboardProximity: Boolean = false,
    val useEditTypeRanking: Boolean = false,
    val frenchPunctuationSpacing: Boolean = false,
    val commaSpace: Boolean = false,
    val autoSpacePunctuation: String = rocks.pkb.plektra.core.Punctuation.DEFAULT_AUTO_SPACE,
    /** Offer German compound/subword repair candidates in the suggestion bar (0% silent damage). */
    val compoundSuggestionsEnabled: Boolean = true,
    /** Feature-flagged silent auto-replace for German compound subword repairs (off by default per WS-R4). */
    val compoundAutocorrectEnabled: Boolean = false,
    /** Phase-2 on-device ONNX KV-Cache LM reranking & next-word prediction (off by default until Gate-3 MediaTek QA). */
    val neuralLmRerankEnabled: Boolean = false,
    /** Phase-2 policy for confidence-gated 2- and 3-word sequences in Slot 2. */
    val multiWordSlotPolicy: MultiWordSlotPolicy = MultiWordSlotPolicy()
)
