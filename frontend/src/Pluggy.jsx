export default function Pluggy({ expression = "idle", className = "" }) {
  const face = {
    idle: (
      <>
        <circle cx="45" cy="58" r="3.3" className="pluggy-eye" />
        <circle cx="68" cy="58" r="3.3" className="pluggy-eye" />
        <path d="M51 71 Q57 76 63 71" className="pluggy-mouth" />
      </>
    ),
    happy: (
      <>
        <path d="M41 59 Q45 53 49 59" className="pluggy-mouth" />
        <path d="M64 59 Q68 53 72 59" className="pluggy-mouth" />
        <path d="M49 68 Q57 79 66 68 Q57 75 49 68" className="pluggy-mouth pluggy-smile" />
      </>
    ),
    concerned: (
      <>
        <ellipse cx="45" cy="59" rx="3.5" ry="4.3" className="pluggy-eye" />
        <ellipse cx="68" cy="59" rx="3.5" ry="4.3" className="pluggy-eye" />
        <path d="M51 74 Q57 68 63 74" className="pluggy-mouth" />
        <path d="M39 50 L47 48 M66 48 L74 50" className="pluggy-brow" />
      </>
    ),
    speaking: (
      <>
        <circle cx="45" cy="57" r="3.3" className="pluggy-eye" />
        <circle cx="68" cy="57" r="3.3" className="pluggy-eye" />
        <ellipse cx="57" cy="71" rx="4" ry="5" className="pluggy-speaking-mouth" />
      </>
    ),
    sleeping: (
      <>
        <path d="M40 59 Q45 64 50 59 M63 59 Q68 64 73 59" className="pluggy-mouth" />
        <path d="M51 73 Q57 75 63 73" className="pluggy-mouth" />
        <text x="79" y="34" className="pluggy-z">z</text>
        <text x="88" y="25" className="pluggy-z pluggy-z-small">z</text>
      </>
    ),
  }[expression] || null;

  return (
    <svg
      className={`pluggy-art pluggy-${expression} ${className}`}
      viewBox="0 0 116 116"
      role="img"
      aria-label={`Pluggy, ${expression}`}
    >
      <defs>
        <linearGradient id="pluggy-body" x1="0" x2="1" y1="0" y2="1">
          <stop offset="0" stopColor="#b6f3e5" />
          <stop offset="1" stopColor="#79d9cc" />
        </linearGradient>
      </defs>
      <path d="M57 18 C54 8 62 4 68 10" className="pluggy-antenna" />
      <circle cx="69" cy="9" r="4" className="pluggy-antenna-tip" />
      <path
        d="M29 42 C29 27 41 18 58 18 C76 18 87 30 87 47 L87 72 C87 91 75 101 58 101 C41 101 29 90 29 72 Z"
        fill="url(#pluggy-body)"
        className="pluggy-body"
      />
      <path d="M31 50 C21 47 20 57 29 62 M85 50 C95 47 96 57 87 62" className="pluggy-arms" />
      <ellipse cx="39" cy="68" rx="5" ry="2.5" className="pluggy-blush" />
      <ellipse cx="77" cy="68" rx="5" ry="2.5" className="pluggy-blush" />
      {face}
      <path d="M43 99 Q42 106 36 107 M72 99 Q73 106 79 107" className="pluggy-feet" />
    </svg>
  );
}
