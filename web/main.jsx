import {StrictMode} from "react";
import {createRoot} from "react-dom/client";
import Review from "./Review.jsx";
import "./app.css";

createRoot(document.getElementById("root")).render(<StrictMode><Review /></StrictMode>);
