const faces = {
  idle: (
    <>
      <ellipse cx="59" cy="73" rx="9" ry="13" className="pluggy-eye-white" />
      <ellipse cx="101" cy="73" rx="9" ry="13" className="pluggy-eye-white" />
      <circle cx="61" cy="75" r="5" className="pluggy-eye-pupil" />
      <circle cx="99" cy="75" r="5" className="pluggy-eye-pupil" />
      <circle cx="63" cy="72" r="2" className="pluggy-eye-glint" />
      <circle cx="101" cy="72" r="2" className="pluggy-eye-glint" />
      <path d="M73 96 Q80 103 87 96" className="pluggy-mouth" />
    </>
  ),
  happy: (
    <>
      <path d="M51 75 Q59 64 67 75" className="pluggy-mouth" />
      <path d="M93 75 Q101 64 109 75" className="pluggy-mouth" />
      <path d="M70 91 Q80 105 91 91 Q80 99 70 91" className="pluggy-smile" />
      <path d="M45 48 L55 44 M105 44 L115 48" className="pluggy-brow" />
      <path d="M34 32 l7 -8 M126 32 l7 -8 M29 48 h-10 M131 48 h10" className="pluggy-confetti" />
    </>
  ),
  concerned: (
    <>
      <ellipse cx="59" cy="74" rx="8" ry="11" className="pluggy-eye-white" />
      <ellipse cx="101" cy="74" rx="8" ry="11" className="pluggy-eye-white" />
      <circle cx="61" cy="76" r="4.5" className="pluggy-eye-pupil" />
      <circle cx="99" cy="76" r="4.5" className="pluggy-eye-pupil" />
      <path d="M50 56 L66 51 M94 51 L110 56" className="pluggy-brow" />
      <path d="M73 100 Q80 94 87 100" className="pluggy-mouth" />
    </>
  ),
  speaking: (
    <>
      <ellipse cx="59" cy="73" rx="9" ry="13" className="pluggy-eye-white" />
      <ellipse cx="101" cy="73" rx="9" ry="13" className="pluggy-eye-white" />
      <circle cx="61" cy="75" r="5" className="pluggy-eye-pupil" />
      <circle cx="99" cy="75" r="5" className="pluggy-eye-pupil" />
      <ellipse cx="80" cy="98" rx="8" ry="10" className="pluggy-speaking-mouth" />
    </>
  ),
  sleeping: (
    <>
      <path d="M50 74 Q59 82 68 74 M92 74 Q101 82 110 74" className="pluggy-mouth" />
      <path d="M73 98 Q80 102 87 98" className="pluggy-mouth" />
      <text x="123" y="38" className="pluggy-z">z</text>
      <text x="135" y="25" className="pluggy-z pluggy-z-small">z</text>
    </>
  ),
  charging: (
    <>
      <ellipse cx="59" cy="73" rx="9" ry="13" className="pluggy-eye-white" />
      <ellipse cx="101" cy="73" rx="9" ry="13" className="pluggy-eye-white" />
      <circle cx="61" cy="75" r="5" className="pluggy-eye-pupil" />
      <circle cx="99" cy="75" r="5" className="pluggy-eye-pupil" />
      <path d="M73 96 Q80 103 87 96" className="pluggy-mouth" />
      <path d="M22 86 l8 -10 5 8 7 -10" className="pluggy-bolt" />
    </>
  ),
  disconnected: (
    <>
      <path d="M50 75 Q59 82 68 75 M92 75 Q101 82 110 75" className="pluggy-mouth" />
      <circle cx="80" cy="94" r="3" className="pluggy-eye-pupil" />
      <path d="M48 55 L63 61 M97 61 L112 55" className="pluggy-brow" />
    </>
  ),
};

export default function Pluggy({ expression = "idle", className = "" }) {
  const face = faces[expression] || faces.idle;
  return (
    <svg className={`pluggy-art pluggy-${expression} ${className}`} viewBox="0 0 160 176" role="img" aria-label={`Pluggy, ${expression}`}>
      <defs>
        <linearGradient id="pluggy-body" x1="0" x2="1" y1="0" y2="1">
          <stop offset="0" stopColor="#b9f0dc" />
          <stop offset="1" stopColor="#63c9ad" />
        </linearGradient>
        <linearGradient id="pluggy-screen" x1="0" x2="0" y1="0" y2="1">
          <stop offset="0" stopColor="#18343b" />
          <stop offset="1" stopColor="#0d222a" />
        </linearGradient>
        <filter id="pluggy-shadow" x="-20%" y="-20%" width="140%" height="160%">
          <feDropShadow dx="0" dy="5" stdDeviation="4" floodColor="#2c8b78" floodOpacity=".18" />
        </filter>
      </defs>
      <ellipse cx="80" cy="164" rx="51" ry="7" className="pluggy-shadow" />
      <path d="M80 25 C77 14 83 8 90 13" className="pluggy-antenna" />
      <ellipse cx="91" cy="11" rx="8" ry="9" className="pluggy-antenna-tip" />
      <ellipse cx="89" cy="8" rx="3" ry="3" className="pluggy-antenna-glint" />
      <path d="M28 82 C13 71 8 83 19 94 M132 82 C147 71 152 83 141 94" className="pluggy-arms" />
      <path d="M35 137 Q27 153 38 160 M125 137 Q133 153 122 160" className="pluggy-legs" />
      <g filter="url(#pluggy-shadow)">
        <rect x="30" y="28" width="100" height="120" rx="47" fill="url(#pluggy-body)" className="pluggy-body" />
        <ellipse cx="45" cy="53" rx="13" ry="7" transform="rotate(-32 45 53)" className="pluggy-highlight" />
        <ellipse cx="26" cy="78" rx="9" ry="15" className="pluggy-ear" />
        <ellipse cx="134" cy="78" rx="9" ry="15" className="pluggy-ear" />
        <rect x="42" y="52" width="76" height="61" rx="29" fill="url(#pluggy-screen)" className="pluggy-screen" />
        {face}
        <ellipse cx="48" cy="106" rx="8" ry="4" className="pluggy-blush" />
        <ellipse cx="112" cy="106" rx="8" ry="4" className="pluggy-blush" />
        <circle cx="80" cy="131" r="14" className="pluggy-heart-ring" />
        <path d="M80 138 C73 133 71 130 71 126 C71 121 77 120 80 124 C83 120 89 121 89 126 C89 130 87 133 80 138Z" className="pluggy-heart" />
      </g>
    </svg>
  );
}
