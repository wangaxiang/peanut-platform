export async function withDecodedBlob(error) {
  const response = error?.response
  if (!(response?.data instanceof Blob)) return error
  try {
    const data = JSON.parse(await response.data.text())
    return { message: error.message, response: { ...response, data } }
  } catch {
    return error
  }
}

export async function decodeBlobError(error, fallback) {
  const decoded = await withDecodedBlob(error)
  return decoded?.response?.data?.msg || decoded?.message || fallback
}
