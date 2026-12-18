/** @type {import('tailwindcss').Config} */
export default {
  content: ['./index.html', './src/**/*.{js,ts,jsx,tsx}'],
  darkMode: 'class',
  theme: {
    extend: {
      fontFamily: {
        sans: ['"Space Grotesk"', '"Inter"', '"Segoe UI"', 'system-ui', 'sans-serif']
      },
      colors: {
        orion: {
          indigo: '#7478F8',
          'indigo-deep': '#3F40C0',
          lime: '#A3E635',
          'lime-deep': '#456900'
        }
      }
    }
  },
  plugins: []
};
