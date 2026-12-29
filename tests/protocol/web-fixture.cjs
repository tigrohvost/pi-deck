// Test-only local fetch binding. Pi replaces globalThis.fetch at startup.
const fetch = async (input) => {
    const url = new URL(input);
    if (url.hostname === "mcp.exa.ai") return new Response("", { status: 503 });
    if (url.hostname === "html.duckduckgo.com")
        return new Response('<form id="challenge-form"></form>', { status: 202 });
    if (url.href === "https://example.com/fixture")
        return new Response("<main>" + "Example data for the test. ".repeat(40) + "</main>");
    if (url.href === "https://example.com/missing")
        return new Response("Not found", { status: 404 });
    if (url.href === "https://r.jina.ai/https://example.com/missing")
        return new Response("Title: Missing\n\nWarning: Target URL returned error 404: Not Found\n\nMarkdown Content:\nNo page.");
    throw new Error("Unexpected network target");
};
