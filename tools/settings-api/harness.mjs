/**
 * Natural-language Settings Assistant Harness (e.g. GPT-6 Luna or offline deterministic mode).
 * Privacy-safe: receives ONLY schema descriptors, recipes, and effective resolutions—
 * never editor text, clipboard entries, or speech keys.
 * Safety: only produces dry-run patch plans; never auto-applies without explicit applyPlan().
 */
export async function askAssistant({
  question,
  context = {},
  engine,
  llmClient = null,
  proposeChanges = false
}) {
  const search = engine.searchCapabilities(question, 8);
  const relevantIds = search.settings.map((s) => s.id);
  const effective = engine.explainEffective(relevantIds, context);

  // Optional external LLM call (OpenAI-compatible, defaulting to gpt-6-luna when configured)
  const apiUrl = process.env.PLEKTRA_LLM_URL;
  const apiKey = process.env.PLEKTRA_LLM_API_KEY;
  const model = process.env.PLEKTRA_LLM_MODEL || "gpt-6-luna";

  let answerText;
  let suggestedChanges = null;
  let mode = "offline-deterministic";

  if (llmClient) {
    mode = "injected-llm";
    const resp = await llmClient({
      model,
      question,
      settings: search.settings,
      recipes: search.recipes,
      effective: effective.resolutions
    });
    answerText = resp.answer;
    suggestedChanges = resp.proposedChanges ?? null;
  } else if (apiUrl && apiKey) {
    mode = `llm:${model}`;
    const systemPrompt = [
      "You are the Plektra Settings Assistant.",
      "Answer strictly from the provided settings catalog, recipes, and effective resolutions.",
      "Never invent setting IDs. Return JSON: { \"answer\": \"...\", \"proposedChanges\": { ... } | null }."
    ].join(" ");
    const payload = {
      model,
      messages: [
        { role: "system", content: systemPrompt },
        {
          role: "user",
          content: JSON.stringify({
            question,
            matchingSettings: search.settings,
            matchingRecipes: search.recipes,
            effectiveResolutions: effective.resolutions
          })
        }
      ],
      temperature: 0.1
    };
    const res = await fetch(apiUrl, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        authorization: `Bearer ${apiKey}`
      },
      body: JSON.stringify(payload)
    });
    if (!res.ok) {
      throw new Error(`LLM endpoint returned HTTP ${res.status}`);
    }
    const json = await res.json();
    const content = json?.choices?.[0]?.message?.content ?? "";
    try {
      const parsed = JSON.parse(content);
      answerText = parsed.answer || content;
      suggestedChanges = parsed.proposedChanges ?? null;
    } catch {
      answerText = content;
    }
  } else {
    // Deterministic local synthesis so the server works immediately with zero API keys
    const topRecipe = search.recipes[0];
    const topSettings = search.settings.slice(0, 4);
    if (topRecipe) {
      answerText = `Yes — Plektra supports "${topRecipe.title}": ${topRecipe.summary} Relevant settings: ${topRecipe.settingIds.join(", ")}.`;
      if (proposeChanges) {
        suggestedChanges = topRecipe.recommendedChanges;
      }
    } else if (topSettings.length > 0) {
      answerText = `Found ${topSettings.length} matching setting(s): ` +
        topSettings.map((s) => `${s.title} (${s.id}): ${s.summary}`).join(" | ");
    } else {
      answerText = "No matching Plektra setting or recipe was found for that query.";
    }
  }

  let dryRunPlan = null;
  if (suggestedChanges && Object.keys(suggestedChanges).length > 0) {
    dryRunPlan = engine.planPatch(suggestedChanges, engine.revision, context);
  }

  return {
    mode,
    revision: engine.revision,
    answer: answerText,
    matchingSettings: search.settings,
    matchingRecipes: search.recipes,
    effective: effective.resolutions,
    dryRunPlan
  };
}
