/** 图标透明边距自动测量与居中放大计算（按 URL 缓存，兼容旧版大边距资源包与新版紧凑资源包）。 */

export interface TrimTransform {
  scale: number
  tx: number
  ty: number
}

const IDENTITY: TrimTransform = { scale: 1, tx: 0, ty: 0 }
const TARGET_FILL = 0.9
const ALREADY_FILLED = 0.88
const MAX_SCALE = 3.4
const ALPHA_THRESHOLD = 8
const MAX_CACHE_ENTRIES = 2048

const cache = new Map<string, TrimTransform>()
let scratchCanvas: HTMLCanvasElement | null = null
let scratchCtx: CanvasRenderingContext2D | null = null

/** 根据非透明像素外接矩形计算居中与放大参数（用于 CSS scale(s) translate(tx%, ty%)）。 */
export function computeTrimTransform(
  width: number,
  height: number,
  minX: number,
  minY: number,
  maxX: number,
  maxY: number,
): TrimTransform {
  if (width <= 2 || height <= 2 || maxX < minX || maxY < minY) return IDENTITY
  const side = Math.max(width, height)
  const bw = maxX - minX + 1
  const bh = maxY - minY + 1
  const span = Math.max(bw, bh) / side
  if (span <= 0 || span >= ALREADY_FILLED) return IDENTITY

  const offsetX = (side - width) / 2
  const offsetY = (side - height) / 2
  const centerX = offsetX + (minX + maxX + 1) / 2
  const centerY = offsetY + (minY + maxY + 1) / 2
  const tx = (0.5 - centerX / side) * 100
  const ty = (0.5 - centerY / side) * 100
  const scale = Math.min(MAX_SCALE, TARGET_FILL / span)
  return {
    scale: Math.round(scale * 1000) / 1000,
    tx: Math.round(tx * 100) / 100,
    ty: Math.round(ty * 100) / 100,
  }
}

export function cachedTrim(src: string): TrimTransform | undefined {
  return cache.get(src)
}

export function measureIconTrim(image: HTMLImageElement, src: string): TrimTransform {
  const existing = cache.get(src)
  if (existing) return existing

  const width = image.naturalWidth
  const height = image.naturalHeight
  if (width <= 2 || height <= 2 || width > 512 || height > 512) {
    remember(src, IDENTITY)
    return IDENTITY
  }

  try {
    if (!scratchCanvas) {
      scratchCanvas = document.createElement('canvas')
      scratchCtx = scratchCanvas.getContext('2d', { willReadFrequently: true })
    }
    if (!scratchCtx) return IDENTITY
    if (scratchCanvas.width !== width || scratchCanvas.height !== height) {
      scratchCanvas.width = width
      scratchCanvas.height = height
    } else {
      scratchCtx.clearRect(0, 0, width, height)
    }
    scratchCtx.drawImage(image, 0, 0, width, height)
    const { data } = scratchCtx.getImageData(0, 0, width, height)

    let minX = width
    let minY = height
    let maxX = -1
    let maxY = -1
    for (let y = 0; y < height; y++) {
      const rowOffset = y * width * 4
      for (let x = 0; x < width; x++) {
        if (data[rowOffset + x * 4 + 3] > ALPHA_THRESHOLD) {
          if (x < minX) minX = x
          if (y < minY) minY = y
          if (x > maxX) maxX = x
          if (y > maxY) maxY = y
        }
      }
    }

    const result = computeTrimTransform(width, height, minX, minY, maxX, maxY)
    remember(src, result)
    return result
  } catch {
    // 跨域或受限 Canvas 上下文下重置共享画布，防止单次污染拖累后续同源图标
    scratchCanvas = null
    scratchCtx = null
    remember(src, IDENTITY)
    return IDENTITY
  }
}

function remember(src: string, value: TrimTransform) {
  if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
  cache.set(src, value)
}

export function trimStyle(transform: TrimTransform): Record<string, string> | undefined {
  if (transform.scale === 1 && transform.tx === 0 && transform.ty === 0) return undefined
  return { transform: `scale(${transform.scale}) translate(${transform.tx}%, ${transform.ty}%)` }
}
