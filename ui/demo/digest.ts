/** Eight bytes that stand for all flows, down to the last bit. */
export async function digest(flows: Float64Array): Promise<string> {
    const bytes = new Uint8Array(await crypto.subtle.digest('SHA-256', flows as Float64Array<ArrayBuffer>));
    return [...bytes.subarray(0, 8)].map((b) => b.toString(16).padStart(2, '0')).join('');
}
