/** Keep the chat catalog in sync with ProviderConnectionService.isEmbeddingModel. */
export const isEmbeddingModel = (id: string) => /embed|^(?:bge-|e5-)/i.test(id);
