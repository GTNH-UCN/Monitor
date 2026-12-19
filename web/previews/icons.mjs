// 只提供预览插画，两套配色分别模拟材质包切换。
export function icon(index, modern) {
  const paint = ['#f39742','#638ad6','#47bdd2','#be9377','#a281e3','#43c69a'][index % 6]
  const metal = modern ? '#364761' : '#b1bec9'
  const light = modern ? '#7186a3' : '#ebeff3'
  const face = [
    '<path d="M11 12h12m-12 5h12m-12 5h12" stroke="currentColor" stroke-width="3"/>',
    '<circle cx="17" cy="17" r="6" fill="none" stroke="currentColor" stroke-width="4"/>',
    '<path fill="currentColor" d="M10 11H24V19H10ZM10 22H16V24H10Z"/>',
    '<path fill="currentColor" d="M17 9l8 8-8 8-8-8Z"/>',
  ][index % 4]
  const machine = `
    <path fill="#405268" d="M6 24 40 6 74 24V61L40 79 6 61Z"/>
    <path fill="${metal}" d="M6 24 40 42V75L6 57Z"/>
    <path fill="#68798a" d="M74 24 40 42V75L74 57Z"/>
    <path fill="${light}" d="M6 24 40 6 74 24 40 42Z"/>
    <path fill="currentColor" d="M6 28 40 46 74 28V34L40 52 6 34Z"/>
    <g transform="matrix(1 .53 0 1 6 24)">
      <rect x="5" y="6" width="24" height="23" fill="${light}"/>
      <rect x="7" y="8" width="20" height="19" fill="#243243"/>${face}
    </g>
    <path stroke="#354454" stroke-width="3" d="M47 56v13m5-16v13m5-16v13m5-16v13m5-16v13"/>
    <path fill="#657485" d="M27 16 40 9 53 16V24L40 31 27 24Z"/>
    <path fill="currentColor" d="M27 16 40 9 53 16 40 23Z"/>
    <path fill="#344455" d="M33 16 40 12 47 16 40 20Z"/>`
  const item = `<path fill="${metal}" d="M6 42 45 21 74 36V50L35 71 6 56Z"/>
    <path fill="currentColor" d="M6 42 45 21 74 36 35 57Z"/>
    <path fill="${light}" d="M6 42 45 21 53 25 14 46Z"/>`
  return `<svg xmlns="http://www.w3.org/2000/svg" width="80" height="84" color="${paint}">${index<12?machine:item}</svg>`
}
