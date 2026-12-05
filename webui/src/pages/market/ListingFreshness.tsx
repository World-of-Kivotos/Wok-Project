import type { ReactElement } from 'react'
import type { MarketListing } from '../../lib/types'

export function ListingFreshness({ listing }: { listing: MarketListing }): ReactElement | null {
  if (listing.freshUntimed) return null
  if (listing.freshRotten) return <span className="text-destructive text-sm">已腐烂</span>
  if (listing.freshHours == null) return null
  return <span className="text-muted-foreground text-sm">剩余 {String(listing.freshHours)} 小时</span>
}
